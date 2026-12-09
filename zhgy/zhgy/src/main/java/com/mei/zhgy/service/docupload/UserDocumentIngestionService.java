package com.mei.zhgy.service.docupload;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mei.zhgy.service.knowledge.KnowledgeBackendException;
import com.mei.zhgy.service.knowledge.KnowledgeChunker;
import com.mei.zhgy.service.storage.TencentCosStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * End-to-end User Document Upload & Lifecycle Service:
 * - 3-layer <=20 MiB hard enforcement (client + /init + COS STS/HeadObject)
 * - SHA-256 instant deduplication
 * - Scoped 10-min COS STS credentials + resumable 1-2MB chunked relay fallback
 * - Fast Lane (1-3s): text extraction + 2-stage relevance gate + session temp chunks -> FAST_READY
 * - Transactional Outbox dispatch for Slow Lane (OCR / VLM / dual vectors / Overlay KG)
 * - Atomic DELETING lock + cascading KG/Milvus/MySQL/COS batch deletion
 */
@Service
public class UserDocumentIngestionService {
    private static final Logger log = LoggerFactory.getLogger(UserDocumentIngestionService.class);

    public static final long MAX_FILE_BYTES = 20L * 1024L * 1024L; // 20 MiB
    public static final int DEFAULT_CHUNK_THRESHOLD = 2 * 1024 * 1024; // 2 MiB
    public static final int DEFAULT_CHUNK_SIZE = 1024 * 1024; // 1 MiB (resilient on 4G weak network)

    private final DataSource dataSource;
    private final UserDocumentSchemaInitializer schema;
    private final TencentCosStorageService cosStorage;
    private final DocumentLayoutExtractor layoutExtractor;
    private final DocumentDomainClassifier domainClassifier;
    private final UserDocumentVectorStore vectorStore;
    private final UserOverlayKnowledgeGraphService overlayKg;
    private final DocumentVisionAnalyzer visionAnalyzer;
    private final UserDocumentSseHub sseHub;
    private final ObjectMapper mapper = new ObjectMapper();
    private UserDocumentOutboxWorker outboxWorker;

    @Value("${farmap.doc-upload.max-file-bytes:20971520}")
    private long maxFileBytes = MAX_FILE_BYTES;

    @Value("${farmap.doc-upload.chunk-threshold-bytes:2097152}")
    private int chunkThresholdBytes = DEFAULT_CHUNK_THRESHOLD;

    @Value("${farmap.doc-upload.chunk-size-bytes:1048576}")
    private int chunkSizeBytes = DEFAULT_CHUNK_SIZE;

    @Value("${farmap.doc-upload.direct-cos-sts-enabled:true}")
    private boolean directCosStsEnabled = true;

    @Value("${farmap.doc-upload.ephemeral-retention-days:7}")
    private int ephemeralRetentionDays = 7;

    @Autowired
    public UserDocumentIngestionService(
            @Autowired(required = false) DataSource dataSource,
            UserDocumentSchemaInitializer schema,
            TencentCosStorageService cosStorage,
            DocumentLayoutExtractor layoutExtractor,
            DocumentDomainClassifier domainClassifier,
            UserDocumentVectorStore vectorStore,
            UserOverlayKnowledgeGraphService overlayKg,
            DocumentVisionAnalyzer visionAnalyzer,
            UserDocumentSseHub sseHub) {
        this.dataSource = dataSource;
        this.schema = schema;
        this.cosStorage = cosStorage;
        this.layoutExtractor = layoutExtractor;
        this.domainClassifier = domainClassifier;
        this.vectorStore = vectorStore;
        this.overlayKg = overlayKg;
        this.visionAnalyzer = visionAnalyzer;
        this.sseHub = sseHub;
    }

    @Autowired(required = false)
    public void setOutboxWorker(@Lazy UserDocumentOutboxWorker worker) {
        this.outboxWorker = worker;
    }

    // ==================== 1. Upload Init (Layer 2 Enforcement + SHA-256 Instant Hit + STS) ====================

    public Map<String, Object> initUpload(Long userId, InitUploadRequest req) {
        requireActor(userId);
        if (req == null || blank(req.fileName())) {
            throw KnowledgeBackendException.validation("请提供上传文件名");
        }
        String fileName = sanitizeFileName(req.fileName());
        if (!DocumentLayoutExtractor.isAllowedExtension(fileName)) {
            throw KnowledgeBackendException.validation("仅支持 PDF、DOCX、PPTX、TXT、Markdown 及 JPG/PNG/WEBP 文件");
        }
        long effectiveMax = Math.min(MAX_FILE_BYTES, maxFileBytes <= 0 ? MAX_FILE_BYTES : maxFileBytes);
        if (req.fileSize() <= 0 || req.fileSize() > effectiveMax) {
            throw KnowledgeBackendException.validation("单文件大小必须为 1B 至 20MB（当前超出 20MB 硬限制）");
        }

        String requestedMode = DocumentDomainClassifier.normalizeMode(req.requestedMode());
        String sessionId = normalizeSessionId(req.sessionId());
        String sha256 = normalizeSha256(req.sha256());
        String contentType = blank(req.contentType()) ? DocumentLayoutExtractor.inferContentType(fileName) : req.contentType().trim();

        schema.ensureSchema();

        // Client SHA-256 preflight instant-dedup check (same user + same hash + compatible track)
        if (!sha256.isEmpty()) {
            Map<String, Object> hit = findInstantDedupMatch(userId, sha256, requestedMode, sessionId);
            if (hit != null) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("instantHit", true);
                out.put("docId", hit.get("docId"));
                out.put("document", hit);
                out.put("message", "文件秒传命中：您已上传过相同文档，已直接复用索引。");
                return out;
            }
        }

        String docId = "doc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        // Start staging under ephemeral/ so abandoned/failed uploads automatically expire via COS lifecycle;
        // AGRI_RELEVANT documents are atomically promoted to users/{userId}/docs/{docId}/raw/ in /complete.
        String initialTrack = DocumentDomainClassifier.MODE_SESSION_ONLY.equals(requestedMode)
                ? DocumentDomainClassifier.TRACK_SESSION_ONLY
                : DocumentDomainClassifier.TRACK_SESSION_ONLY;
        String cosPrefix = buildEphemeralPrefix(userId, sessionId, docId);
        String cosRawKey = cosPrefix + "raw/" + fileName;

        boolean multipart = req.fileSize() > Math.max(512 * 1024, chunkThresholdBytes);
        String cosUploadId = null;
        try {
            if (multipart) {
                cosUploadId = cosStorage.initiateMultipartUpload(cosRawKey, contentType);
            }
        } catch (IOException ex) {
            throw KnowledgeBackendException.persistence("初始化对象存储分块上传失败", ex);
        }

        // Layer-3 scoped STS temporary credentials (10-min TTL, single objectKey lock, cos:content-length <= 20MB or <=2MB/part)
        TencentCosStorageService.ScopedStsCredentials sts = (directCosStsEnabled && cosStorage.configured())
                ? cosStorage.issueScopedUploadCredentials(cosRawKey, multipart ? TencentCosStorageService.MAX_PART_BYTES : effectiveMax, multipart)
                : null;

        Instant now = Instant.now();
        insertDocumentRow(docId, userId, sessionId, fileName, contentType, req.fileSize(),
                sha256.isEmpty() ? "0".repeat(64) : sha256, initialTrack, requestedMode,
                cosPrefix, cosRawKey, cosUploadId, "INITIATED", now);

        int partSize = Math.max(512 * 1024, Math.min((int) TencentCosStorageService.MAX_PART_BYTES, chunkSizeBytes));
        int totalParts = multipart ? (int) Math.ceil((double) req.fileSize() / partSize) : 1;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instantHit", false);
        out.put("docId", docId);
        out.put("sessionId", sessionId);
        out.put("fileName", fileName);
        out.put("fileSize", req.fileSize());
        out.put("contentType", contentType);
        out.put("requestedMode", requestedMode);
        out.put("maxFileBytes", effectiveMax);
        out.put("multipart", multipart);
        out.put("chunkThresholdBytes", chunkThresholdBytes);
        out.put("chunkSizeBytes", partSize);
        out.put("totalParts", totalParts);
        out.put("concurrency", 3);
        out.put("cosPrefix", cosPrefix);
        out.put("cosRawKey", cosRawKey);
        out.put("uploadId", cosUploadId);
        out.put("cosConfigured", cosStorage.configured());
        out.put("uploadStrategy", sts != null ? "DIRECT_COS_STS_WITH_RELAY_FALLBACK" : "CHUNKED_RELAY");
        if (sts != null) {
            out.put("sts", sts);
        }
        out.put("relayPartUrlTemplate", "/api/v2/agentd/uploads/" + docId + "/parts/{partNumber}");
        out.put("relayDirectUrl", "/api/v2/agentd/uploads/" + docId + "/direct");
        out.put("completeUrl", "/api/v2/agentd/uploads/" + docId + "/complete");
        return out;
    }

    // ==================== 2. Resumable Chunk Relay & Small File Relay ====================

    public Map<String, Object> uploadPart(Long userId, String docId, int partNumber, byte[] bytes) {
        requireActor(userId);
        if (partNumber < 1 || partNumber > 25) {
            throw KnowledgeBackendException.validation("分块序号非法（允许 1..25）");
        }
        if (bytes == null || bytes.length == 0 || bytes.length > TencentCosStorageService.MAX_PART_BYTES) {
            throw KnowledgeBackendException.validation("单个分块大小必须在 1B 至 2MB 之间");
        }
        DocRecord doc = requireOwnedDoc(userId, docId);
        if ("DELETING".equals(doc.status) || "DELETED".equals(doc.status)) {
            throw KnowledgeBackendException.validation("文档正在删除，已中止上传");
        }
        String uploadId = doc.cosUploadId;
        if (blank(uploadId)) {
            try {
                uploadId = cosStorage.initiateMultipartUpload(doc.cosRawKey, doc.contentType);
                updateUploadIdAndStatus(docId, userId, uploadId, "UPLOADING");
            } catch (IOException ex) {
                throw KnowledgeBackendException.persistence("初始化分块上传失败", ex);
            }
        }
        try {
            String eTag = cosStorage.uploadMultipartPart(doc.cosRawKey, uploadId, partNumber, bytes);
            return Map.of(
                    "docId", docId,
                    "partNumber", partNumber,
                    "eTag", eTag,
                    "size", bytes.length,
                    "uploadId", uploadId
            );
        } catch (IOException ex) {
            throw KnowledgeBackendException.persistence("分块写入对象存储失败", ex);
        }
    }

    public Map<String, Object> uploadSingleDirectRelay(Long userId, String docId, byte[] bytes) {
        requireActor(userId);
        long effectiveMax = Math.min(MAX_FILE_BYTES, maxFileBytes <= 0 ? MAX_FILE_BYTES : maxFileBytes);
        if (bytes == null || bytes.length == 0 || bytes.length > effectiveMax) {
            throw KnowledgeBackendException.validation("文件大小超出 20MB 限制");
        }
        DocRecord doc = requireOwnedDoc(userId, docId);
        if ("DELETING".equals(doc.status) || "DELETED".equals(doc.status)) {
            throw KnowledgeBackendException.validation("文档正在删除，已中止上传");
        }
        try {
            cosStorage.putBytes(doc.cosRawKey, bytes, doc.contentType);
            updateStatus(docId, userId, "UPLOADING", null);
            return Map.of("docId", docId, "size", bytes.length, "cosRawKey", doc.cosRawKey, "status", "UPLOADED");
        } catch (IOException ex) {
            throw KnowledgeBackendException.persistence("上传原始文件至对象存储失败", ex);
        }
    }

    // ==================== 3. Complete Upload + Layer-3 HeadObject + Fast Lane (1-3s) ====================

    public Map<String, Object> completeUpload(Long userId, String docId, CompleteUploadRequest req) {
        requireActor(userId);
        DocRecord doc = requireOwnedDoc(userId, docId);
        if ("DELETING".equals(doc.status) || "DELETED".equals(doc.status)) {
            throw KnowledgeBackendException.validation("文档已删除，无法完成入库");
        }

        // Strict idempotency for repeated /complete calls on an already-completed or in-flight document
        // (e.g., client replay after SHA-256 instant hit): return existing summary without re-queuing deep ingest!
        if ("OVERLAY_INDEXED".equals(doc.status) || "SESSION_MEDIA_READY".equals(doc.status)
                || "MEDIA_AND_KG_READY".equals(doc.status) || "SESSION_READY".equals(doc.status)
                || "DEEP_PROCESSING".equals(doc.status) || "FAST_READY".equals(doc.status)) {
            Map<String, Object> existingView = getDocumentSummary(userId, docId);
            Map<String, Object> replay = new LinkedHashMap<>();
            replay.put("docId", docId);
            replay.put("status", doc.status);
            replay.put("track", doc.track);
            replay.put("idempotentReplay", true);
            replay.put("asyncDeepQueued", false);
            replay.put("userHint", "文档已完成入库或正在后台索引，已直接复用既有结果。");
            replay.put("document", existingView);
            return replay;
        }

        // Complete server-side multipart upload if relay parts were uploaded
        if (req != null && req.parts() != null && !req.parts().isEmpty() && !blank(doc.cosUploadId)
                && (req.directCosUploaded() == null || !req.directCosUploaded())) {
            try {
                List<TencentCosStorageService.UploadedPart> parts = req.parts().stream()
                        .map(p -> new TencentCosStorageService.UploadedPart(p.partNumber(), p.eTag()))
                        .toList();
                cosStorage.completeMultipartUpload(doc.cosRawKey, doc.cosUploadId, parts);
            } catch (IOException ex) {
                cosStorage.abortMultipartUpload(doc.cosRawKey, doc.cosUploadId);
                updateStatus(docId, userId, "FAILED", "分块合并失败：" + ex.getMessage());
                throw KnowledgeBackendException.persistence("分块合并失败", ex);
            }
        }

        // Layer 3 Hard Enforcement: verify real merged size via COS HeadObject <= 20 MiB
        long effectiveMax = Math.min(MAX_FILE_BYTES, maxFileBytes <= 0 ? MAX_FILE_BYTES : maxFileBytes);
        long actualSize = cosStorage.headObjectContentLength(doc.cosRawKey);
        if (actualSize <= 0) {
            updateStatus(docId, userId, "FAILED", "对象存储中未找到已上传文件");
            throw KnowledgeBackendException.validation("未检测到已上传的对象存储文件，请重新上传");
        }
        if (actualSize > effectiveMax) {
            // Maliciously concatenated >20MB object -> immediately destroy in COS!
            cosStorage.deleteObject(doc.cosRawKey);
            updateStatus(docId, userId, "FAILED", "服务端 HeadObject 校验超限（" + actualSize + "B > 20MB），已销毁");
            throw KnowledgeBackendException.validation("文件实际大小超过 20MB 硬限制，服务端已自动清理并拒收");
        }

        // Download raw bytes & verify magic bytes
        byte[] rawBytes;
        try {
            rawBytes = cosStorage.getObjectBytes(doc.cosRawKey, effectiveMax);
        } catch (IOException ex) {
            updateStatus(docId, userId, "FAILED", "读取对象存储文件失败");
            throw KnowledgeBackendException.persistence("读取已上传文件失败", ex);
        }
        if (!layoutExtractor.verifyMagicBytes(doc.fileName, rawBytes)) {
            cosStorage.deleteObject(doc.cosRawKey);
            updateStatus(docId, userId, "FAILED", "文件魔数与扩展名不匹配，已拒收");
            throw KnowledgeBackendException.validation("文件格式魔数校验不通过，请确认文件未损坏或伪装扩展名");
        }

        String actualSha256 = sha256Hex(rawBytes);

        // ===== Fast Lane (target 1-3s) =====
        DocumentLayoutExtractor.FastExtractResult fast;
        try {
            fast = layoutExtractor.extractFastText(doc.fileName, rawBytes);
        } catch (Exception ex) {
            updateStatus(docId, userId, "FAILED", "轻量文本解析失败：" + ex.getMessage());
            throw KnowledgeBackendException.validation("文档解析失败：" + ex.getMessage());
        }

        // Two-stage Domain Relevance Gate (<5ms rule + ~300-500ms deepseek-v4.1-flash)
        String requestedMode = req != null && !blank(req.requestedMode())
                ? DocumentDomainClassifier.normalizeMode(req.requestedMode())
                : doc.requestedMode;
        DocumentDomainClassifier.ClassificationResult gate =
                domainClassifier.classify(doc.fileName, fast.fullText(), requestedMode);

        // Enforce COS path governance based on track
        String finalTrack = gate.track();
        String finalPrefix = doc.cosPrefix;
        String finalRawKey = doc.cosRawKey;
        if (DocumentDomainClassifier.TRACK_USER_OVERLAY.equals(finalTrack) && !doc.cosPrefix.startsWith("users/")) {
            String targetPrefix = buildUserOverlayPrefix(userId, docId);
            String targetRawKey = targetPrefix + "raw/" + doc.fileName;
            try {
                cosStorage.copyObject(doc.cosRawKey, targetRawKey);
                cosStorage.deletePrefix(doc.cosPrefix);
                finalPrefix = targetPrefix;
                finalRawKey = targetRawKey;
            } catch (IOException ex) {
                log.warn("COS promote to users/ failed, keeping current key: {}", ex.getMessage());
            }
        }

        Instant now = Instant.now();
        List<FastChunkRecord> fastChunks = buildFastChunks(docId, userId, finalTrack, doc.sessionId, gate.cropScope(), fast);

        boolean needsRealtimeOcr = fast.isScanned();
        boolean isSessionTrack = DocumentDomainClassifier.TRACK_SESSION_ONLY.equals(finalTrack);
        boolean needsDeepOverlay = DocumentDomainClassifier.TRACK_USER_OVERLAY.equals(finalTrack) && !needsRealtimeOcr;
        boolean needsDeepSessionMedia = isSessionTrack && !needsRealtimeOcr && fast.hasVisualElements();
        boolean needsAsyncSessionTextVec = isSessionTrack && !needsRealtimeOcr && !fast.hasVisualElements()
                && !fastChunks.isEmpty() && vectorStore.isMilvusAvailable();

        String nextStatus = needsRealtimeOcr ? "OCR_PROCESSING"
                : (isSessionTrack && !needsDeepSessionMedia ? "SESSION_READY" : "FAST_READY");

        // Transactional persist: update doc + write fast chunks + enqueue Outbox/Job
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE user_documents SET file_size = ?, sha256 = ?, track = ?, requested_mode = ?, "
                                + "domain_classification = ?, crop_scope = ?, classification_confidence = ?, "
                                + "classification_reason = ?, cos_prefix = ?, cos_raw_key = ?, status = ?, "
                                + "fast_ready_at = ?, page_count = ?, chunk_count = ?, is_scanned = ?, "
                                + "version = version + 1, updated_at = ? "
                                + "WHERE doc_id = ? AND owner_user_id = ? AND status NOT IN ('DELETING','DELETED')")) {
                    ps.setLong(1, actualSize);
                    ps.setString(2, actualSha256);
                    ps.setString(3, finalTrack);
                    ps.setString(4, requestedMode);
                    ps.setString(5, gate.domain());
                    ps.setString(6, gate.cropScope());
                    ps.setDouble(7, gate.confidence());
                    ps.setString(8, truncate(gate.reason(), 250));
                    ps.setString(9, finalPrefix);
                    ps.setString(10, finalRawKey);
                    ps.setString(11, nextStatus);
                    ps.setTimestamp(12, needsRealtimeOcr ? null : Timestamp.from(now));
                    ps.setInt(13, fast.pageCount());
                    ps.setInt(14, fastChunks.size());
                    ps.setBoolean(15, fast.isScanned());
                    ps.setTimestamp(16, Timestamp.from(now));
                    ps.setString(17, docId);
                    ps.setLong(18, userId);
                    int updated = ps.executeUpdate();
                    if (updated == 0) {
                        conn.rollback();
                        throw KnowledgeBackendException.validation("文档已被删除或并发修改");
                    }
                }

                // Replace any prior fast-lane chunks idempotently before writing fast-lane chunks
                try (PreparedStatement delFast = conn.prepareStatement(
                        "DELETE FROM user_doc_chunks WHERE doc_id = ? AND owner_user_id = ? AND is_fast_lane = TRUE")) {
                    delFast.setString(1, docId);
                    delFast.setLong(2, userId);
                    delFast.executeUpdate();
                }
                insertFastChunks(conn, fastChunks, now);

                // Enqueue Outbox + Job for Slow Lane (include sha256 so OutboxWorker verifies raw immutability)
                if (needsRealtimeOcr) {
                    enqueueJobAndOutbox(conn, docId, userId, "REALTIME", "FAST_OCR", "ENQUEUE_REALTIME_OCR", 95,
                            Map.of("docId", docId, "ownerUserId", userId, "sha256", actualSha256), now);
                } else if (needsDeepOverlay) {
                    enqueueJobAndOutbox(conn, docId, userId, "DEEP", "DEEP_MULTIMODAL_KG", "ENQUEUE_DEEP_INGEST", 60,
                            Map.of("docId", docId, "ownerUserId", userId, "track", finalTrack, "sha256", actualSha256), now);
                } else if (needsDeepSessionMedia) {
                    enqueueJobAndOutbox(conn, docId, userId, "DEEP", "DEEP_SESSION_MEDIA", "ENQUEUE_DEEP_INGEST", 50,
                            Map.of("docId", docId, "ownerUserId", userId, "track", finalTrack, "sha256", actualSha256), now);
                } else if (needsAsyncSessionTextVec) {
                    enqueueJobAndOutbox(conn, docId, userId, "DEEP", "INDEX_SESSION_TEXT", "ENQUEUE_DEEP_INGEST", 40,
                            Map.of("docId", docId, "ownerUserId", userId, "track", finalTrack, "sha256", actualSha256), now);
                }

                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        } catch (KnowledgeBackendException ex) {
            throw ex;
        } catch (Exception ex) {
            throw KnowledgeBackendException.persistence("完成文档快车道入库失败", ex);
        }

        Map<String, Object> docView = getDocumentSummary(userId, docId);
        // Push immediate SSE update
        sseHub.publish(userId, nextStatus, Map.of(
                "docId", docId,
                "status", nextStatus,
                "track", finalTrack,
                "domainClassification", gate.domain(),
                "cropScope", gate.cropScope(),
                "classificationReason", gate.reason(),
                "lockedToSessionOnly", gate.lockedToSessionOnly(),
                "isScanned", fast.isScanned(),
                "document", docView
        ));

        if (outboxWorker != null && (needsRealtimeOcr || needsDeepOverlay || needsDeepSessionMedia || needsAsyncSessionTextVec)) {
            outboxWorker.wakeUp();
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("docId", docId);
        response.put("status", nextStatus);
        response.put("track", finalTrack);
        response.put("domainClassification", gate.domain());
        response.put("cropScope", gate.cropScope());
        response.put("classificationConfidence", gate.confidence());
        response.put("classificationStage", gate.stage());
        response.put("classificationReason", gate.reason());
        response.put("lockedToSessionOnly", gate.lockedToSessionOnly());
        response.put("isScanned", fast.isScanned());
        response.put("fastChunkCount", fastChunks.size());
        response.put("asyncDeepQueued", needsRealtimeOcr || needsDeepOverlay || needsDeepSessionMedia);
        response.put("userHint", needsRealtimeOcr
                ? "检测到扫描件/纯图文档，正在加速 OCR 解析，完成后将实时通知。"
                : DocumentDomainClassifier.TRACK_USER_OVERLAY.equals(finalTrack)
                ? "已就绪，可立即提问 · 后台正在深度解析配图图表与叠加农事图谱。"
                : "已就绪，可立即提问（已隔离为仅当前会话有效，切换新对话后不会带出）。");
        response.put("document", docView);
        return response;
    }

    // ==================== 4. Downgrade to Session-Only & Cascading Delete ====================

    /**
     * Downgrades a USER_OVERLAY document to SESSION_ONLY:
     * strips Overlay KG, deletes overlay Milvus vectors, relocates COS objects to ephemeral/,
     * and binds chunks/media strictly to targetSessionId.
     */
    public Map<String, Object> downgradeToSession(Long userId, String docId, String targetSessionId) {
        requireActor(userId);
        DocRecord doc = requireOwnedDoc(userId, docId);
        if ("DELETING".equals(doc.status) || "DELETED".equals(doc.status)) {
            throw KnowledgeBackendException.validation("文档已删除");
        }
        String effectiveSession = normalizeSessionId(blank(targetSessionId) ? doc.sessionId : targetSessionId);
        if (DocumentDomainClassifier.TRACK_SESSION_ONLY.equals(doc.track)) {
            return Map.of("docId", docId, "track", doc.track, "sessionId", effectiveSession, "changed", false);
        }

        // 1. Strip from Overlay KG (strictly USER_OVERLAY + owner_user_id)
        overlayKg.removeDocumentFromOverlayKg(docId, userId);
        // 2. Delete from Milvus USER_OVERLAY collections
        vectorStore.deleteByDoc(docId, userId);

        // 3. Relocate raw file to ephemeral/ prefix
        String newPrefix = buildEphemeralPrefix(userId, effectiveSession, docId);
        String newRawKey = newPrefix + "raw/" + doc.fileName;
        try {
            if (!newRawKey.equals(doc.cosRawKey)) {
                cosStorage.copyObject(doc.cosRawKey, newRawKey);
                cosStorage.deletePrefix(doc.cosPrefix);
            }
        } catch (Exception ex) {
            log.warn("Relocate COS prefix during downgrade failed for docId={}: {}", docId, ex.getMessage());
        }

        Instant now = Instant.now();
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE user_documents SET track = 'SESSION_ONLY', requested_mode = 'SESSION_ONLY', "
                                + "session_id = ?, cos_prefix = ?, cos_raw_key = ?, status = 'SESSION_READY', "
                                + "version = version + 1, updated_at = ? WHERE doc_id = ? AND owner_user_id = ?")) {
                    ps.setString(1, effectiveSession);
                    ps.setString(2, newPrefix);
                    ps.setString(3, newRawKey);
                    ps.setTimestamp(4, Timestamp.from(now));
                    ps.setString(5, docId);
                    ps.setLong(6, userId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE user_doc_chunks SET scope = 'SESSION_ONLY', session_id = ? WHERE doc_id = ? AND owner_user_id = ?")) {
                    ps.setString(1, effectiveSession);
                    ps.setString(2, docId);
                    ps.setLong(3, userId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE doc_media_units SET scope = 'SESSION_ONLY', session_id = ? WHERE doc_id = ? AND owner_user_id = ?")) {
                    ps.setString(1, effectiveSession);
                    ps.setString(2, docId);
                    ps.setLong(3, userId);
                    ps.executeUpdate();
                }
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        } catch (Exception ex) {
            throw KnowledgeBackendException.persistence("降级文档为仅当前会话失败", ex);
        }

        Map<String, Object> summary = getDocumentSummary(userId, docId);
        sseHub.publish(userId, "DOWNGRADED", Map.of("docId", docId, "track", "SESSION_ONLY", "sessionId", effectiveSession, "document", summary));
        return Map.of("docId", docId, "track", "SESSION_ONLY", "sessionId", effectiveSession, "changed", true, "document", summary);
    }

    /**
     * Full cascading deletion:
     * 1) Optimistic-locked DELETING state circuit breaker (aborts any running async job)
     * 2) Strip user Overlay KG attributions, orphan USER_OVERLAY edges/entities, and entity-media links (SYSTEM untouched)
     * 3) Delete Milvus vectors (doc_id && owner_user_id)
     * 4) Delete MySQL doc_chunk_media_links, doc_media_units, user_doc_chunks
     * 5) High-priority Outbox COS_DELETE_PREFIX batch physical cleanup -> DELETED
     */
    public Map<String, Object> deleteDocument(Long userId, String docId) {
        requireActor(userId);
        DocRecord doc = requireOwnedDoc(userId, docId);
        if ("DELETED".equals(doc.status)) {
            return Map.of("docId", docId, "status", "DELETED", "alreadyDeleted", true);
        }

        Instant now = Instant.now();
        // 1. Atomic DELETING lock on user_documents + abort pending/running jobs
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE user_documents SET status = 'DELETING', version = version + 1, updated_at = ? "
                                + "WHERE doc_id = ? AND owner_user_id = ? AND version = ?")) {
                    ps.setTimestamp(1, Timestamp.from(now));
                    ps.setString(2, docId);
                    ps.setLong(3, userId);
                    ps.setLong(4, doc.version);
                    if (ps.executeUpdate() == 0) {
                        conn.rollback();
                        throw KnowledgeBackendException.validation("文档状态正在并发变更，请稍后重试删除");
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE doc_ingest_jobs SET status = 'DELETING', updated_at = ? "
                                + "WHERE doc_id = ? AND owner_user_id = ? AND status IN ('PENDING','RUNNING')")) {
                    ps.setTimestamp(1, Timestamp.from(now));
                    ps.setString(2, docId);
                    ps.setLong(3, userId);
                    ps.executeUpdate();
                }
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        } catch (KnowledgeBackendException ex) {
            throw ex;
        } catch (Exception ex) {
            throw KnowledgeBackendException.persistence("锁定删除状态失败", ex);
        }

        sseHub.publish(userId, "DELETING", Map.of("docId", docId, "status", "DELETING"));

        // 2. Strip Overlay KG (strictly USER_OVERLAY & owner_user_id, SYSTEM untouched!)
        var kgDeleted = overlayKg.removeDocumentFromOverlayKg(docId, userId);

        // 3. Delete Milvus vectors across user collections
        vectorStore.deleteByDoc(docId, userId);

        // 4. Delete relational media/links/chunks + enqueue high-priority COS batch cleanup in Outbox
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                execDeleteByDoc(conn, "DELETE FROM doc_chunk_media_links WHERE doc_id = ? AND owner_user_id = ?", docId, userId);
                execDeleteByDoc(conn, "DELETE FROM doc_media_units WHERE doc_id = ? AND owner_user_id = ?", docId, userId);
                execDeleteByDoc(conn, "DELETE FROM user_doc_chunks WHERE doc_id = ? AND owner_user_id = ?", docId, userId);

                // Enqueue high-priority retryable COS prefix delete event in doc_outbox_events
                Map<String, Object> cosPayload = new LinkedHashMap<>();
                cosPayload.put("docId", docId);
                cosPayload.put("ownerUserId", userId);
                cosPayload.put("cosPrefix", doc.cosPrefix);
                cosPayload.put("cosRawKey", doc.cosRawKey);
                cosPayload.put("cosUploadId", doc.cosUploadId == null ? "" : doc.cosUploadId);
                enqueueOutboxOnly(conn, docId, userId, "COS_DELETE_PREFIX", 100, cosPayload, now);
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        } catch (Exception ex) {
            throw KnowledgeBackendException.persistence("清理文档索引与提交 COS 清理任务失败", ex);
        }

        // Execute immediate best-effort COS cleanup synchronously (Outbox guarantees retry if transient network issue)
        int cosDeletedCount = 0;
        boolean cosDoneNow = false;
        try {
            if (!blank(doc.cosUploadId)) {
                cosStorage.abortMultipartUpload(doc.cosRawKey, doc.cosUploadId);
            }
            cosDeletedCount = cosStorage.deletePrefix(doc.cosPrefix);
            markCosDeleteCompleted(docId, userId);
            cosDoneNow = true;
        } catch (Exception ex) {
            log.warn("Immediate COS prefix delete deferred to outbox retry for docId={}: {}", docId, ex.getMessage());
            if (outboxWorker != null) outboxWorker.wakeUp();
        }

        String finalStatus = cosDoneNow ? "DELETED" : "DELETING";
        sseHub.publish(userId, finalStatus, Map.of(
                "docId", docId,
                "status", finalStatus,
                "cosDeletedObjects", cosDeletedCount,
                "removedKgEntities", kgDeleted.removedEntities(),
                "removedKgEdges", kgDeleted.removedEdges(),
                "removedKgMediaLinks", kgDeleted.removedMediaLinks()
        ));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("docId", docId);
        out.put("status", finalStatus);
        out.put("cosPrefix", doc.cosPrefix);
        out.put("cosDeletedObjects", cosDeletedCount);
        out.put("removedKgEntities", kgDeleted.removedEntities());
        out.put("removedKgEdges", kgDeleted.removedEdges());
        out.put("removedKgMediaLinks", kgDeleted.removedMediaLinks());
        return out;
    }

    // ==================== 5. Queries & Agent Tool Helpers ====================

    public List<Map<String, Object>> listDocuments(Long userId, String track, String sessionId) {
        requireActor(userId);
        schema.ensureSchema();
        StringBuilder sql = new StringBuilder(
                "SELECT doc_id, owner_user_id, session_id, file_name, content_type, file_size, sha256, track, "
                        + "requested_mode, domain_classification, crop_scope, classification_confidence, "
                        + "classification_reason, cos_prefix, cos_raw_key, status, fast_ready_at, deep_ready_at, "
                        + "page_count, chunk_count, media_count, is_scanned, error_message, created_at, updated_at "
                        + "FROM user_documents WHERE owner_user_id = ? AND status != 'DELETED' ");
        List<Object> params = new ArrayList<>();
        params.add(userId);
        if (!blank(track) && !"ALL".equalsIgnoreCase(track)) {
            sql.append("AND track = ? ");
            params.add(track.trim().toUpperCase(Locale.ROOT));
        }
        if (!blank(sessionId)) {
            sql.append("AND session_id = ? ");
            params.add(sessionId.trim());
        }
        sql.append("ORDER BY created_at DESC LIMIT 100");

        List<Map<String, Object>> list = new ArrayList<>();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                if (params.get(i) instanceof Long l) ps.setLong(i + 1, l);
                else ps.setString(i + 1, String.valueOf(params.get(i)));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) list.add(docRowToMap(rs));
            }
        } catch (Exception ex) {
            log.warn("listDocuments failed: {}", ex.getMessage());
        }
        return list;
    }

    public Map<String, Object> getDocumentDetail(Long userId, String docId) {
        requireActor(userId);
        Map<String, Object> summary = getDocumentSummary(userId, docId);
        if (summary == null || "DELETED".equalsIgnoreCase(String.valueOf(summary.get("status")))) {
            throw KnowledgeBackendException.notFound("USER_DOC_NOT_FOUND", "文档不存在或已被删除", docId);
        }
        List<Map<String, Object>> mediaList = vectorStore.listMediaByDoc(userId, docId).stream()
                .map(UserDocumentVectorStore.UserMediaHit::toMap)
                .toList();
        summary.put("mediaUnits", mediaList);
        String cosRawKey = String.valueOf(summary.getOrDefault("cosRawKey", ""));
        if (!blank(cosRawKey)) {
            summary.put("downloadUrl", cosStorage.generateSignedGetUrl(cosRawKey, Duration.ofMinutes(30)));
        }
        return summary;
    }

    /**
     * Retries OCR / multimodal ingestion for a scanned or degraded document (OCR_DEGRADED / FAILED).
     */
    public Map<String, Object> retryOcr(Long userId, String docId) {
        requireActor(userId);
        DocRecord doc = requireOwnedDoc(userId, docId);
        if ("DELETING".equals(doc.status) || "DELETED".equals(doc.status)) {
            throw KnowledgeBackendException.validation("文档已删除，无法重试解析");
        }
        Instant now = Instant.now();
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE user_documents SET status = 'OCR_PROCESSING', error_message = NULL, "
                                + "version = version + 1, updated_at = ? WHERE doc_id = ? AND owner_user_id = ?")) {
                    ps.setTimestamp(1, Timestamp.from(now));
                    ps.setString(2, docId);
                    ps.setLong(3, userId);
                    ps.executeUpdate();
                }
                enqueueJobAndOutbox(conn, docId, userId, "REALTIME", "FAST_OCR", "ENQUEUE_REALTIME_OCR", 95,
                        Map.of("docId", docId, "ownerUserId", userId, "retry", true), now);
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        } catch (KnowledgeBackendException ex) {
            throw ex;
        } catch (Exception ex) {
            throw KnowledgeBackendException.persistence("提交重新 OCR 解析任务失败", ex);
        }
        Map<String, Object> docView = getDocumentSummary(userId, docId);
        sseHub.publish(userId, "OCR_PROCESSING", Map.of(
                "docId", docId, "status", "OCR_PROCESSING", "document", docView
        ));
        if (outboxWorker != null) outboxWorker.wakeUp();
        return Map.of("docId", docId, "status", "OCR_PROCESSING", "message", "已重新提交扫描件 OCR 解析任务", "document", docView);
    }

    public boolean hasActiveSessionDocuments(Long userId, String sessionId) {
        if (dataSource == null || userId == null || blank(sessionId)) return false;
        schema.ensureSchema();
        String sql = "SELECT COUNT(*) FROM user_documents WHERE owner_user_id = ? AND session_id = ? "
                + "AND track = 'SESSION_ONLY' AND status IN ('FAST_READY','SESSION_READY','SESSION_MEDIA_READY','OCR_PROCESSING','OCR_DEGRADED','DEEP_PROCESSING','MEDIA_AND_KG_READY')";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, userId);
            ps.setString(2, sessionId.trim());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        } catch (Exception ex) {
            return false;
        }
    }

    public List<Map<String, Object>> listActiveSessionDocumentSummaries(Long userId, String sessionId) {
        if (dataSource == null || userId == null || blank(sessionId)) return List.of();
        schema.ensureSchema();
        String sql = "SELECT doc_id, file_name, track, status, domain_classification, crop_scope, page_count, chunk_count, media_count "
                + "FROM user_documents WHERE owner_user_id = ? AND session_id = ? "
                + "AND status IN ('FAST_READY','SESSION_READY','SESSION_MEDIA_READY','OCR_PROCESSING','OCR_DEGRADED','DEEP_PROCESSING','MEDIA_AND_KG_READY','OVERLAY_INDEXED') "
                + "ORDER BY created_at DESC LIMIT 12";
        List<Map<String, Object>> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, userId);
            ps.setString(2, sessionId.trim());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("docId", rs.getString("doc_id"));
                    item.put("fileName", rs.getString("file_name"));
                    item.put("track", rs.getString("track"));
                    item.put("status", rs.getString("status"));
                    item.put("domainClassification", rs.getString("domain_classification"));
                    item.put("cropScope", rs.getString("crop_scope"));
                    item.put("pageCount", rs.getInt("page_count"));
                    item.put("chunkCount", rs.getInt("chunk_count"));
                    item.put("mediaCount", rs.getInt("media_count"));
                    out.add(item);
                }
            }
        } catch (Exception ex) {
            log.debug("listActiveSessionDocumentSummaries failed: {}", ex.getMessage());
        }
        return out;
    }

    /**
     * Lightweight summary of a user's persistent USER_OVERLAY agricultural documents across all sessions,
     * injected into Agent harness `environment.userOverlayDocuments` so new conversations never suffer
     * from a personal-document blind spot.
     */
    public List<Map<String, Object>> listActiveOverlayDocumentSummaries(Long userId) {
        if (dataSource == null || userId == null || userId <= 0) return List.of();
        schema.ensureSchema();
        String sql = "SELECT doc_id, file_name, crop_scope, chunk_count, media_count, status "
                + "FROM user_documents WHERE owner_user_id = ? AND track = 'USER_OVERLAY' "
                + "AND status IN ('FAST_READY','DEEP_PROCESSING','MEDIA_AND_KG_READY','OVERLAY_INDEXED','OCR_PROCESSING','OCR_DEGRADED') "
                + "ORDER BY created_at DESC LIMIT 20";
        List<Map<String, Object>> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("docId", rs.getString("doc_id"));
                    item.put("fileName", rs.getString("file_name"));
                    item.put("cropScope", rs.getString("crop_scope"));
                    item.put("chunkCount", rs.getInt("chunk_count"));
                    item.put("mediaCount", rs.getInt("media_count"));
                    item.put("status", rs.getString("status"));
                    out.add(item);
                }
            }
        } catch (Exception ex) {
            log.debug("listActiveOverlayDocumentSummaries failed: {}", ex.getMessage());
        }
        return out;
    }

    public boolean hasAnyUserMedia(Long userId, String sessionId) {
        if (dataSource == null || userId == null) return false;
        schema.ensureSchema();
        String sql = "SELECT COUNT(*) FROM doc_media_units m JOIN user_documents d ON m.doc_id = d.doc_id "
                + "WHERE m.owner_user_id = ? AND d.status NOT IN ('DELETING','DELETED') "
                + "AND (m.scope = 'USER_OVERLAY' OR (m.scope = 'SESSION_ONLY' AND m.session_id = ?))";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, userId);
            ps.setString(2, sessionId == null ? "" : sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        } catch (Exception ex) {
            return false;
        }
    }

    private static final int SESSION_CHUNK_MAX_CHARS = 1200;
    private static final int SESSION_MEDIA_DESC_MAX_CHARS = 360;
    private static final int SESSION_MEDIA_STRUCT_MAX_CHARS = 600;
    private static final int SESSION_TOTAL_PAYLOAD_MAX_CHARS = 18_000;

    /**
     * Powers the Agent's dynamic `search_session_document` tool (strictly bound to current session_id).
     * Enforces per-chunk (<=1,200 chars) and total response payload (<=18,000 chars) budgets so tool
     * replies never exceed PiAgentRuntime's MAX_TOOL_TEXT (30,000) and force wasted retries.
     */
    public Map<String, Object> searchSessionDocuments(Long userId, String sessionId, String query, int topK) {
        if (userId == null || blank(sessionId)) {
            return Map.of("status", "EMPTY", "chunks", List.of(), "mediaUnits", List.of());
        }
        int limit = Math.max(1, Math.min(8, topK <= 0 ? 5 : topK));
        List<UserDocumentVectorStore.UserChunkHit> hits = vectorStore.searchSessionText(userId, sessionId.trim(), query, limit);
        List<String> chunkIds = hits.stream().map(h -> h.chunkId).toList();
        Map<String, List<UserDocumentVectorStore.UserMediaHit>> mediaByChunk = vectorStore.loadLinkedMediaForChunks(userId, chunkIds);

        List<Map<String, Object>> chunkItems = new ArrayList<>();
        Map<String, Map<String, Object>> attachedMedia = new LinkedHashMap<>();
        java.util.TreeSet<Integer> availablePages = new java.util.TreeSet<>();
        int usedChars = 600; // reserve envelope overhead
        boolean truncated = false;
        int omittedChunks = 0;

        for (var h : hits) {
            if (h.pageNum > 0) availablePages.add(h.pageNum);
            String rawContent = h.content == null ? "" : h.content.trim();
            boolean chunkTrimmed = rawContent.length() > SESSION_CHUNK_MAX_CHARS;
            String boundedContent = chunkTrimmed
                    ? rawContent.substring(0, SESSION_CHUNK_MAX_CHARS) + "…[段落已截断]"
                    : rawContent;

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("chunkId", h.chunkId);
            item.put("docId", h.docId);
            item.put("documentTitle", h.docTitle);
            item.put("pageNum", h.pageNum);
            item.put("unitType", h.unitType);
            if (h.mediaId != null && !h.mediaId.isBlank()) item.put("mediaId", h.mediaId);
            item.put("citationTag", "[SES#" + h.docId + "#" + h.chunkId + "]");
            item.put("content", boundedContent);
            if (chunkTrimmed) {
                item.put("chunkTruncated", true);
                truncated = true;
            }
            List<UserDocumentVectorStore.UserMediaHit> linked = mediaByChunk.getOrDefault(h.chunkId, List.of());
            if (!linked.isEmpty()) {
                item.put("linkedMediaIds", linked.stream().map(m -> m.mediaId).toList());
            }

            int itemLen = estimateJsonLength(item);
            if (!chunkItems.isEmpty() && usedChars + itemLen > SESSION_TOTAL_PAYLOAD_MAX_CHARS - 3600) {
                truncated = true;
                omittedChunks++;
                continue;
            }
            usedChars += itemLen;
            chunkItems.add(item);

            for (var m : linked) {
                if (attachedMedia.size() >= 6) break;
                Map<String, Object> compactMedia = compactSessionMedia(m);
                int mLen = estimateJsonLength(compactMedia);
                if (usedChars + mLen <= SESSION_TOTAL_PAYLOAD_MAX_CHARS) {
                    if (attachedMedia.putIfAbsent(m.mediaId, compactMedia) == null) {
                        usedChars += mLen;
                    }
                } else {
                    truncated = true;
                }
            }
        }
        if (attachedMedia.isEmpty()) {
            for (var m : vectorStore.listSessionMedia(userId, sessionId.trim())) {
                if (m.pageNum > 0) availablePages.add(m.pageNum);
                if (attachedMedia.size() >= 6) {
                    truncated = true;
                    break;
                }
                Map<String, Object> compactMedia = compactSessionMedia(m);
                int mLen = estimateJsonLength(compactMedia);
                if (usedChars + mLen > SESSION_TOTAL_PAYLOAD_MAX_CHARS) {
                    truncated = true;
                    break;
                }
                if (attachedMedia.putIfAbsent(m.mediaId, compactMedia) == null) {
                    usedChars += mLen;
                }
            }
        }

        int hitCount = chunkItems.size() + attachedMedia.size();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", hitCount == 0 ? "EMPTY" : "READY");
        out.put("scope", "SESSION_ONLY");
        out.put("sessionId", sessionId);
        out.put("chunks", chunkItems);
        out.put("mediaUnits", new ArrayList<>(attachedMedia.values()));
        out.put("hitCount", hitCount);
        out.put("empty", hitCount == 0);
        out.put("truncated", truncated);
        if (omittedChunks > 0) out.put("omittedChunks", omittedChunks);
        if (!availablePages.isEmpty()) out.put("availablePages", new ArrayList<>(availablePages));
        if (truncated) {
            out.put("truncationHint", "结果已按相关性裁剪至安全体积（≤18,000字符）；如需某页或图表细节请按页码/关键词收窄查询，或对指定 mediaId 调用 inspect_document_media。");
        }
        return out;
    }

    private Map<String, Object> compactSessionMedia(UserDocumentVectorStore.UserMediaHit m) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("mediaId", m.mediaId);
        map.put("docId", m.docId);
        map.put("docTitle", m.docTitle);
        map.put("mediaType", m.mediaType);
        map.put("pageNum", m.pageNum);
        if (m.captionText != null && !m.captionText.isBlank()) {
            map.put("captionText", m.captionText.length() > 140 ? m.captionText.substring(0, 140) + "…" : m.captionText);
        }
        if (m.detailedDescription != null && !m.detailedDescription.isBlank()) {
            map.put("detailedDescription", m.detailedDescription.length() > SESSION_MEDIA_DESC_MAX_CHARS
                    ? m.detailedDescription.substring(0, SESSION_MEDIA_DESC_MAX_CHARS) + "…"
                    : m.detailedDescription);
        }
        if (m.structuredDataJson != null && !m.structuredDataJson.isBlank()) {
            map.put("structuredDataJson", m.structuredDataJson.length() > SESSION_MEDIA_STRUCT_MAX_CHARS
                    ? m.structuredDataJson.substring(0, SESSION_MEDIA_STRUCT_MAX_CHARS) + "…"
                    : m.structuredDataJson);
        }
        if (m.imageUrl != null && !m.imageUrl.isBlank()) {
            map.put("imageUrl", m.imageUrl);
        }
        return map;
    }

    private int estimateJsonLength(Object obj) {
        try {
            return mapper.writeValueAsString(obj).length();
        } catch (Exception ex) {
            return 1024;
        }
    }

    /**
     * Powers the Agent's on-demand secondary visual inspection ("按需二次看图").
     * Verifies strict ownership and session boundary before sending signed COS image to GLM-5.3-flash.
     */
    public Map<String, Object> inspectMediaUnit(Long userId, String sessionId, String mediaId, String visualQuestion) {
        if (userId == null || blank(mediaId)) {
            return Map.of(
                    "status", "MISSING_MEDIA_ID",
                    "message", "缺少有效 mediaId。",
                    "assistantInstruction", "必须先调用 search_multimodal_knowledge 或 search_session_document，从返回结果获取真实 mediaId 后再调用 inspect_document_media。"
            );
        }
        Map<String, UserDocumentVectorStore.UserMediaHit> found = vectorStore.loadMediaMapByIds(userId, List.of(mediaId.trim()));
        UserDocumentVectorStore.UserMediaHit unit = found.get(mediaId.trim());
        if (unit == null) {
            return Map.of(
                    "status", "NOT_FOUND",
                    "message", "未找到该配图或无权限访问。",
                    "assistantInstruction", "请勿凭空猜测 mediaId；请先调用 search_multimodal_knowledge 或 search_session_document 获取真实返回的 mediaId，若检索无匹配图表则直接依据正文作答。"
            );
        }
        if ("SESSION_ONLY".equals(unit.scope) && (blank(sessionId) || !sessionId.trim().equals(unit.sessionId))) {
            return Map.of("status", "FORBIDDEN_CROSS_SESSION", "message", "该配图属于其他临时会话，当前会话不可访问");
        }

        String imageSource = unit.imageUrl;
        // Prefer inline <=1280px compressed base64 from COS bytes so VLM respects visual resolution guardrail & avoids egress issues
        try {
            if (!blank(unit.cosKey)) {
                byte[] imgBytes = cosStorage.getObjectBytes(unit.cosKey, 6 * 1024 * 1024L);
                DocumentLayoutExtractor.CompressedImage bounded = layoutExtractor.compressToMaxEdge(
                        imgBytes, DocumentLayoutExtractor.MAX_IMAGE_LONG_EDGE);
                byte[] sendBytes = bounded != null ? bounded.bytes() : imgBytes;
                imageSource = "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(sendBytes);
            }
        } catch (Exception ex) {
            log.debug("Using signed URL fallback for secondary visual inspection: {}", ex.getMessage());
        }

        String answer = visionAnalyzer.inspectVisualDetail(imageSource, visualQuestion, unit.detailedDescription);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "READY");
        out.put("mediaId", unit.mediaId);
        out.put("docId", unit.docId);
        out.put("docTitle", unit.docTitle);
        out.put("pageNum", unit.pageNum);
        out.put("mediaType", unit.mediaType);
        out.put("modelUsed", visionAnalyzer.getActiveModelLabel());
        out.put("visualAnswer", answer);
        out.put("structuredDataJson", unit.structuredDataJson);
        out.put("imageUrl", unit.imageUrl);
        return out;
    }

    /** Scheduled cleanup for expired SESSION_ONLY ephemeral documents (> retentionDays). */
    public int cleanupExpiredEphemeralDocuments() {
        if (dataSource == null) return 0;
        schema.ensureSchema();
        Instant cutoff = Instant.now().minus(Duration.ofDays(Math.max(1, ephemeralRetentionDays)));
        List<DocRecord> expired = new ArrayList<>();
        String sql = "SELECT doc_id, owner_user_id, session_id, file_name, content_type, track, requested_mode, "
                + "cos_prefix, cos_raw_key, cos_upload_id, status, version "
                + "FROM user_documents WHERE track = 'SESSION_ONLY' AND status != 'DELETED' AND updated_at < ? LIMIT 50";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(cutoff));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) expired.add(readDocRecord(rs));
            }
        } catch (Exception ex) {
            log.debug("cleanupExpiredEphemeralDocuments query failed: {}", ex.getMessage());
            return 0;
        }
        int cleaned = 0;
        int totalCosDeleted = 0;
        for (DocRecord d : expired) {
            try {
                Map<String, Object> res = deleteDocument(d.ownerUserId, d.docId);
                cleaned++;
                Object cosDel = res.get("cosDeletedObjects");
                if (cosDel instanceof Number n) totalCosDeleted += n.intValue();
            } catch (Exception ex) {
                log.debug("Failed to cleanup expired ephemeral doc {}: {}", d.docId, ex.getMessage());
            }
        }
        if (cleaned > 0) {
            log.info("[EphemeralRetentionAudit] retentionDays={} cleanedDocs={} cleanedCosObjects={}",
                    ephemeralRetentionDays, cleaned, totalCosDeleted);
        }
        return cleaned;
    }

    // ==================== Internal DB Helpers ====================

    Map<String, Object> getDocumentSummary(Long userId, String docId) {
        if (dataSource == null) return null;
        schema.ensureSchema();
        String sql = "SELECT doc_id, owner_user_id, session_id, file_name, content_type, file_size, sha256, track, "
                + "requested_mode, domain_classification, crop_scope, classification_confidence, "
                + "classification_reason, cos_prefix, cos_raw_key, status, fast_ready_at, deep_ready_at, "
                + "page_count, chunk_count, media_count, is_scanned, error_message, created_at, updated_at "
                + "FROM user_documents WHERE doc_id = ? AND owner_user_id = ?";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, docId);
            ps.setLong(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return docRowToMap(rs);
            }
        } catch (Exception ex) {
            log.debug("getDocumentSummary failed: {}", ex.getMessage());
        }
        return null;
    }

    private Map<String, Object> findInstantDedupMatch(Long userId, String sha256, String requestedMode, String sessionId) {
        if (dataSource == null) return null;
        String sql;
        boolean sessionMode = DocumentDomainClassifier.MODE_SESSION_ONLY.equals(requestedMode);
        if (sessionMode) {
            sql = "SELECT doc_id, owner_user_id, session_id, file_name, content_type, file_size, sha256, track, "
                    + "requested_mode, domain_classification, crop_scope, classification_confidence, "
                    + "classification_reason, cos_prefix, cos_raw_key, status, fast_ready_at, deep_ready_at, "
                    + "page_count, chunk_count, media_count, is_scanned, error_message, created_at, updated_at "
                    + "FROM user_documents WHERE owner_user_id = ? AND sha256 = ? AND track = 'SESSION_ONLY' AND session_id = ? "
                    + "AND status IN ('FAST_READY','SESSION_READY','SESSION_MEDIA_READY','MEDIA_AND_KG_READY') ORDER BY created_at DESC LIMIT 1";
        } else {
            sql = "SELECT doc_id, owner_user_id, session_id, file_name, content_type, file_size, sha256, track, "
                    + "requested_mode, domain_classification, crop_scope, classification_confidence, "
                    + "classification_reason, cos_prefix, cos_raw_key, status, fast_ready_at, deep_ready_at, "
                    + "page_count, chunk_count, media_count, is_scanned, error_message, created_at, updated_at "
                    + "FROM user_documents WHERE owner_user_id = ? AND sha256 = ? AND track = 'USER_OVERLAY' "
                    + "AND status IN ('FAST_READY','DEEP_PROCESSING','OVERLAY_INDEXED','MEDIA_AND_KG_READY') ORDER BY created_at DESC LIMIT 1";
        }
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, userId);
            ps.setString(2, sha256);
            if (sessionMode) ps.setString(3, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return docRowToMap(rs);
            }
        } catch (Exception ex) {
            log.debug("SHA-256 instant dedup lookup failed: {}", ex.getMessage());
        }
        return null;
    }

    private List<FastChunkRecord> buildFastChunks(String docId, Long userId, String track, String sessionId,
                                                  String cropScope, DocumentLayoutExtractor.FastExtractResult fast) {
        List<FastChunkRecord> out = new ArrayList<>();
        int idx = 0;
        if (fast.pageTexts() != null) {
            for (var page : fast.pageTexts()) {
                if (page.text() == null || page.text().isBlank()) continue;
                for (String piece : KnowledgeChunker.chunk(page.text(), 1000, 120)) {
                    String cid = docId + "-f-" + (++idx);
                    out.add(new FastChunkRecord(cid, docId, userId, track, sessionId, cropScope, "TEXT", idx, page.pageNum(), piece, sha256Hex(piece.getBytes(StandardCharsets.UTF_8))));
                }
            }
        }
        if (fast.tables() != null) {
            for (var tbl : fast.tables()) {
                if (tbl.markdown() == null || tbl.markdown().isBlank()) continue;
                String cid = docId + "-ft-" + (++idx);
                String body = (blank(tbl.caption()) ? "" : tbl.caption() + "\n") + tbl.markdown();
                out.add(new FastChunkRecord(cid, docId, userId, track, sessionId, cropScope, "TABLE", idx, tbl.pageNum(), body, sha256Hex(body.getBytes(StandardCharsets.UTF_8))));
            }
        }
        return out;
    }

    private void insertFastChunks(Connection conn, List<FastChunkRecord> chunks, Instant now) throws Exception {
        if (chunks.isEmpty()) return;
        String sql = "INSERT INTO user_doc_chunks (chunk_id, doc_id, owner_user_id, scope, session_id, crop_scope, "
                + "unit_type, media_id, chunk_index, page_num, content, content_hash, is_fast_lane, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, TRUE, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (FastChunkRecord c : chunks) {
                ps.setString(1, c.chunkId);
                ps.setString(2, c.docId);
                ps.setLong(3, c.ownerUserId);
                ps.setString(4, c.scope);
                ps.setString(5, c.sessionId);
                ps.setString(6, c.cropScope);
                ps.setString(7, c.unitType);
                ps.setInt(8, c.chunkIndex);
                ps.setInt(9, c.pageNum);
                ps.setString(10, c.content);
                ps.setString(11, c.contentHash);
                ps.setTimestamp(12, Timestamp.from(now));
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void enqueueJobAndOutbox(Connection conn, String docId, Long userId, String queueName, String jobType,
                                     String eventType, int priority, Map<String, Object> payload, Instant now) throws Exception {
        // Avoid queuing duplicate active outbox events for the same (docId, eventType) unless explicitly forced/retried
        boolean isRetry = Boolean.TRUE.equals(payload.get("retry")) || Boolean.TRUE.equals(payload.get("forceReindex"));
        if (!isRetry) {
            try (PreparedStatement check = conn.prepareStatement(
                    "SELECT COUNT(*) FROM doc_outbox_events WHERE doc_id = ? AND owner_user_id = ? "
                            + "AND event_type = ? AND status IN ('PENDING','PROCESSING')")) {
                check.setString(1, docId);
                check.setLong(2, userId);
                check.setString(3, eventType);
                try (ResultSet rs = check.executeQuery()) {
                    if (rs.next() && rs.getInt(1) > 0) {
                        log.debug("Skipping duplicate outbox event {} for docId={}", eventType, docId);
                        return;
                    }
                }
            }
        }
        String jobId = "job-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO doc_ingest_jobs (job_id, doc_id, owner_user_id, queue_name, job_type, status, progress_pct, "
                        + "stage_message, attempts, max_attempts, next_run_at, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, 'PENDING', 5, '已入队等待异步处理', 0, 3, ?, 0, ?, ?)")) {
            ps.setString(1, jobId);
            ps.setString(2, docId);
            ps.setLong(3, userId);
            ps.setString(4, queueName);
            ps.setString(5, jobType);
            ps.setTimestamp(6, Timestamp.from(now));
            ps.setTimestamp(7, Timestamp.from(now));
            ps.setTimestamp(8, Timestamp.from(now));
            ps.executeUpdate();
        }
        Map<String, Object> fullPayload = new LinkedHashMap<>(payload);
        fullPayload.put("jobId", jobId);
        fullPayload.put("jobType", jobType);
        enqueueOutboxOnly(conn, docId, userId, eventType, priority, fullPayload, now);
    }

    private void enqueueOutboxOnly(Connection conn, String docId, Long userId, String eventType, int priority,
                                   Map<String, Object> payload, Instant now) throws Exception {
        String eventId = "evt-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO doc_outbox_events (event_id, doc_id, owner_user_id, event_type, payload_json, priority, "
                        + "status, attempts, next_retry_at, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 'PENDING', 0, ?, ?, ?)")) {
            ps.setString(1, eventId);
            ps.setString(2, docId);
            ps.setLong(3, userId);
            ps.setString(4, eventType);
            ps.setString(5, mapper.writeValueAsString(payload));
            ps.setInt(6, priority);
            ps.setTimestamp(7, Timestamp.from(now));
            ps.setTimestamp(8, Timestamp.from(now));
            ps.setTimestamp(9, Timestamp.from(now));
            ps.executeUpdate();
        }
    }

    private void markCosDeleteCompleted(String docId, Long userId) {
        Instant now = Instant.now();
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE doc_outbox_events SET status = 'DONE', updated_at = ? "
                            + "WHERE doc_id = ? AND owner_user_id = ? AND event_type = 'COS_DELETE_PREFIX' AND status = 'PENDING'")) {
                ps.setTimestamp(1, Timestamp.from(now));
                ps.setString(2, docId);
                ps.setLong(3, userId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE user_documents SET status = 'DELETED', version = version + 1, updated_at = ? "
                            + "WHERE doc_id = ? AND owner_user_id = ?")) {
                ps.setTimestamp(1, Timestamp.from(now));
                ps.setString(2, docId);
                ps.setLong(3, userId);
                ps.executeUpdate();
            }
        } catch (Exception ex) {
            log.debug("markCosDeleteCompleted failed: {}", ex.getMessage());
        }
    }

    private void insertDocumentRow(String docId, Long userId, String sessionId, String fileName, String contentType,
                                   long fileSize, String sha256, String track, String requestedMode,
                                   String cosPrefix, String cosRawKey, String cosUploadId, String status, Instant now) {
        String sql = "INSERT INTO user_documents (doc_id, owner_user_id, session_id, file_name, content_type, file_size, "
                + "sha256, track, requested_mode, crop_scope, cos_prefix, cos_raw_key, cos_upload_id, status, "
                + "page_count, chunk_count, media_count, is_scanned, version, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'none', ?, ?, ?, ?, 0, 0, 0, FALSE, 0, ?, ?)";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, docId);
            ps.setLong(2, userId);
            ps.setString(3, sessionId);
            ps.setString(4, fileName);
            ps.setString(5, contentType);
            ps.setLong(6, fileSize);
            ps.setString(7, sha256);
            ps.setString(8, track);
            ps.setString(9, requestedMode);
            ps.setString(10, cosPrefix);
            ps.setString(11, cosRawKey);
            ps.setString(12, cosUploadId);
            ps.setString(13, status);
            ps.setTimestamp(14, Timestamp.from(now));
            ps.setTimestamp(15, Timestamp.from(now));
            ps.executeUpdate();
        } catch (Exception ex) {
            throw KnowledgeBackendException.persistence("初始化用户文档元数据失败", ex);
        }
    }

    private DocRecord requireOwnedDoc(Long userId, String docId) {
        if (dataSource == null) throw KnowledgeBackendException.persistence("数据库不可用", null);
        schema.ensureSchema();
        String sql = "SELECT doc_id, owner_user_id, session_id, file_name, content_type, track, requested_mode, "
                + "cos_prefix, cos_raw_key, cos_upload_id, status, version "
                + "FROM user_documents WHERE doc_id = ? AND owner_user_id = ?";
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, docId);
            ps.setLong(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw KnowledgeBackendException.notFound("USER_DOC_NOT_FOUND", "文档不存在或无权限访问", docId);
                }
                return readDocRecord(rs);
            }
        } catch (KnowledgeBackendException ex) {
            throw ex;
        } catch (Exception ex) {
            throw KnowledgeBackendException.persistence("读取文档记录失败", ex);
        }
    }

    private DocRecord readDocRecord(ResultSet rs) throws Exception {
        return new DocRecord(
                rs.getString("doc_id"),
                rs.getLong("owner_user_id"),
                rs.getString("session_id"),
                rs.getString("file_name"),
                rs.getString("content_type"),
                rs.getString("track"),
                rs.getString("requested_mode"),
                rs.getString("cos_prefix"),
                rs.getString("cos_raw_key"),
                rs.getString("cos_upload_id"),
                rs.getString("status"),
                rs.getLong("version")
        );
    }

    private void updateUploadIdAndStatus(String docId, Long userId, String uploadId, String status) {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "UPDATE user_documents SET cos_upload_id = ?, status = ?, updated_at = ? WHERE doc_id = ? AND owner_user_id = ?")) {
            ps.setString(1, uploadId);
            ps.setString(2, status);
            ps.setTimestamp(3, Timestamp.from(Instant.now()));
            ps.setString(4, docId);
            ps.setLong(5, userId);
            ps.executeUpdate();
        } catch (Exception ignored) { }
    }

    private void updateStatus(String docId, Long userId, String status, String errorMsg) {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "UPDATE user_documents SET status = ?, error_message = ?, updated_at = ? WHERE doc_id = ? AND owner_user_id = ?")) {
            ps.setString(1, status);
            ps.setString(2, truncate(errorMsg, 500));
            ps.setTimestamp(3, Timestamp.from(Instant.now()));
            ps.setString(4, docId);
            ps.setLong(5, userId);
            ps.executeUpdate();
        } catch (Exception ignored) { }
    }

    private void execDeleteByDoc(Connection conn, String sql, String docId, Long userId) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, docId);
            ps.setLong(2, userId);
            ps.executeUpdate();
        }
    }

    private Map<String, Object> docRowToMap(ResultSet rs) throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("docId", rs.getString("doc_id"));
        m.put("ownerUserId", rs.getLong("owner_user_id"));
        m.put("sessionId", rs.getString("session_id"));
        m.put("fileName", rs.getString("file_name"));
        m.put("contentType", rs.getString("content_type"));
        m.put("fileSize", rs.getLong("file_size"));
        m.put("sha256", rs.getString("sha256"));
        m.put("track", rs.getString("track"));
        m.put("requestedMode", rs.getString("requested_mode"));
        m.put("domainClassification", rs.getString("domain_classification"));
        m.put("cropScope", rs.getString("crop_scope"));
        m.put("classificationConfidence", rs.getObject("classification_confidence"));
        m.put("classificationReason", rs.getString("classification_reason"));
        m.put("cosPrefix", rs.getString("cos_prefix"));
        m.put("cosRawKey", rs.getString("cos_raw_key"));
        m.put("status", rs.getString("status"));
        Timestamp fastAt = rs.getTimestamp("fast_ready_at");
        Timestamp deepAt = rs.getTimestamp("deep_ready_at");
        m.put("fastReadyAt", fastAt == null ? null : fastAt.toInstant().toString());
        m.put("deepReadyAt", deepAt == null ? null : deepAt.toInstant().toString());
        m.put("pageCount", rs.getInt("page_count"));
        m.put("chunkCount", rs.getInt("chunk_count"));
        m.put("mediaCount", rs.getInt("media_count"));
        m.put("isScanned", rs.getBoolean("is_scanned"));
        m.put("errorMessage", rs.getString("error_message"));
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp updated = rs.getTimestamp("updated_at");
        m.put("createdAt", created == null ? null : created.toInstant().toString());
        m.put("updatedAt", updated == null ? null : updated.toInstant().toString());
        return m;
    }

    public static String buildUserOverlayPrefix(Long userId, String docId) {
        return "users/" + userId + "/docs/" + docId + "/";
    }

    public static String buildEphemeralPrefix(Long userId, String sessionId, String docId) {
        String safeSess = (sessionId == null || sessionId.isBlank()) ? "default" : sessionId.replaceAll("[^a-zA-Z0-9._-]", "-");
        return "ephemeral/" + userId + "/" + safeSess + "/" + docId + "/";
    }

    private void requireActor(Long userId) {
        if (userId == null || userId <= 0) throw KnowledgeBackendException.forbidden(null);
    }

    private String sanitizeFileName(String raw) {
        String leaf = raw.replace('\\', '/');
        int slash = leaf.lastIndexOf('/');
        if (slash >= 0) leaf = leaf.substring(slash + 1);
        String cleaned = leaf.replaceAll("[\\r\\n\\t<>:\"|?*]", "_").trim();
        if (cleaned.isEmpty()) cleaned = "document.bin";
        return cleaned.length() > 180 ? cleaned.substring(cleaned.length() - 180) : cleaned;
    }

    private String normalizeSessionId(String s) {
        if (blank(s)) return "session-" + UUID.randomUUID().toString().substring(0, 12);
        String clean = s.trim();
        return clean.length() > 120 ? clean.substring(0, 120) : clean;
    }

    private String normalizeSha256(String s) {
        if (blank(s)) return "";
        String lower = s.trim().toLowerCase(Locale.ROOT);
        return lower.matches("[0-9a-f]{64}") ? lower : "";
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private boolean blank(String s) { return s == null || s.isBlank(); }
    private String truncate(String s, int max) { return s == null ? null : (s.length() <= max ? s : s.substring(0, max)); }

    private record DocRecord(
            String docId, Long ownerUserId, String sessionId, String fileName, String contentType,
            String track, String requestedMode, String cosPrefix, String cosRawKey,
            String cosUploadId, String status, long version
    ) {}

    private record FastChunkRecord(
            String chunkId, String docId, Long ownerUserId, String scope, String sessionId,
            String cropScope, String unitType, int chunkIndex, int pageNum, String content, String contentHash
    ) {}

    public record InitUploadRequest(
            String fileName,
            long fileSize,
            String contentType,
            String sha256,
            String sessionId,
            String requestedMode
    ) {}

    public record PartInfo(int partNumber, String eTag) {}

    public record CompleteUploadRequest(
            String requestedMode,
            Boolean directCosUploaded,
            List<PartInfo> parts
    ) {}
}
