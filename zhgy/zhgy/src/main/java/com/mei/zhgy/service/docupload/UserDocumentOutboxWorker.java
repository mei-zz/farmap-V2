package com.mei.zhgy.service.docupload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mei.zhgy.service.knowledge.KnowledgeChunker;
import com.mei.zhgy.service.knowledge.MultimodalKnowledgeSearchService;
import com.mei.zhgy.service.storage.TencentCosStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Dual-Lane MySQL Transactional Outbox & Async Worker:
 * - High-priority lane (REALTIME): COS batch deletion retries + scanned PDF/image OCR (GLM-5.3-flash)
 * - Deep lane (DEEP): bbox visual cropping, COS derived upload, GLM-5.3-flash multimodal analysis,
 *   1152-dim visual + 1024-dim text vector indexing, chunk-media linking, and Overlay KG enrichment.
 *
 * Checks DELETING status circuit-breaker before every DB/Milvus/COS write stage.
 */
@Component
public class UserDocumentOutboxWorker {
    private static final Logger log = LoggerFactory.getLogger(UserDocumentOutboxWorker.class);

    private final DataSource dataSource;
    private final UserDocumentSchemaInitializer schema;
    private final TencentCosStorageService cosStorage;
    private final DocumentLayoutExtractor layoutExtractor;
    private final DocumentDomainClassifier domainClassifier;
    private final DocumentVisionAnalyzer visionAnalyzer;
    private final UserDocumentVectorStore vectorStore;
    private final UserOverlayKnowledgeGraphService overlayKg;
    private final MultimodalKnowledgeSearchService multimodalSearch;
    private final UserDocumentSseHub sseHub;
    private final UserDocumentIngestionService ingestionService;
    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${farmap.doc-ingest.worker.enabled:true}")
    private boolean workerEnabled = true;

    @Value("${farmap.doc-ingest.worker.poll-interval-ms:1500}")
    private long pollIntervalMs = 1500;

    @Value("${farmap.doc-ingest.worker.max-visual-units-per-doc:12}")
    private int maxVisualUnitsPerDoc = 12;

    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "farmap-doc-outbox-poller");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService realtimePool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "farmap-doc-realtime");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService deepPool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "farmap-doc-deep");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean polling = new AtomicBoolean(false);
    private volatile boolean stopped = false;

    @Autowired
    public UserDocumentOutboxWorker(
            @Autowired(required = false) DataSource dataSource,
            UserDocumentSchemaInitializer schema,
            TencentCosStorageService cosStorage,
            DocumentLayoutExtractor layoutExtractor,
            DocumentDomainClassifier domainClassifier,
            DocumentVisionAnalyzer visionAnalyzer,
            UserDocumentVectorStore vectorStore,
            UserOverlayKnowledgeGraphService overlayKg,
            @Autowired(required = false) MultimodalKnowledgeSearchService multimodalSearch,
            UserDocumentSseHub sseHub,
            UserDocumentIngestionService ingestionService) {
        this.dataSource = dataSource;
        this.schema = schema;
        this.cosStorage = cosStorage;
        this.layoutExtractor = layoutExtractor;
        this.domainClassifier = domainClassifier;
        this.visionAnalyzer = visionAnalyzer;
        this.vectorStore = vectorStore;
        this.overlayKg = overlayKg;
        this.multimodalSearch = multimodalSearch;
        this.sseHub = sseHub;
        this.ingestionService = ingestionService;
    }

    @PostConstruct
    public void start() {
        if (!workerEnabled || dataSource == null) return;
        poller.scheduleWithFixedDelay(this::pollOnceSafe, 2000, Math.max(500, pollIntervalMs), TimeUnit.MILLISECONDS);
        poller.scheduleWithFixedDelay(this::cleanupEphemeralSafe, 10, 60, TimeUnit.MINUTES);
    }

    public void wakeUp() {
        if (!workerEnabled || stopped || dataSource == null) return;
        poller.execute(this::pollOnceSafe);
    }

    /** Public synchronous entry point for deterministic tests and manual trigger. */
    public void drainPendingOnce() {
        pollOnceSafe();
    }

    /** Claims and runs all currently due outbox events synchronously on the caller thread (for deterministic testing). */
    public int drainPendingSynchronously() {
        if (dataSource == null) return 0;
        schema.ensureSchema();
        int processed = 0;
        try {
            while (true) {
                List<OutboxEvent> due = claimDueOutboxEvents(16);
                if (due.isEmpty()) break;
                for (OutboxEvent evt : due) {
                    handleEvent(evt);
                    processed++;
                }
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Synchronous outbox drain failed", ex);
        }
        return processed;
    }

    private void cleanupEphemeralSafe() {
        try {
            int count = ingestionService.cleanupExpiredEphemeralDocuments();
            if (count > 0) log.info("Cleaned up {} expired ephemeral session documents", count);
        } catch (Exception ex) {
            log.debug("Ephemeral cleanup skipped: {}", ex.getMessage());
        }
    }

    private void pollOnceSafe() {
        if (stopped || dataSource == null || !polling.compareAndSet(false, true)) return;
        try {
            schema.ensureSchema();
            List<OutboxEvent> due = claimDueOutboxEvents(6);
            for (OutboxEvent evt : due) {
                if ("COS_DELETE_PREFIX".equals(evt.eventType) || "ENQUEUE_REALTIME_OCR".equals(evt.eventType)) {
                    realtimePool.execute(() -> handleEvent(evt));
                } else {
                    deepPool.execute(() -> handleEvent(evt));
                }
            }
        } catch (Exception ex) {
            log.debug("Outbox poll skipped: {}", ex.getMessage());
        } finally {
            polling.set(false);
        }
    }

    /** Executes one outbox event synchronously (also directly callable by tests). */
    public void handleEvent(OutboxEvent evt) {
        try {
            JsonNode payload = mapper.readTree(evt.payloadJson);
            switch (evt.eventType) {
                case "COS_DELETE_PREFIX" -> processCosDelete(evt, payload);
                case "ENQUEUE_REALTIME_OCR" -> processRealtimeOcr(evt, payload);
                case "ENQUEUE_DEEP_INGEST" -> processDeepIngest(evt, payload);
                default -> markOutboxDone(evt.eventId);
            }
        } catch (Exception ex) {
            log.warn("Outbox event {} ({}) failed: {}", evt.eventId, evt.eventType, ex.getMessage());
            scheduleOutboxRetry(evt, ex.getMessage());
        }
    }

    // ==================== 1. High-Priority COS Batch Cleanup ====================

    private void processCosDelete(OutboxEvent evt, JsonNode payload) {
        String cosPrefix = payload.path("cosPrefix").asText("");
        String cosRawKey = payload.path("cosRawKey").asText("");
        String cosUploadId = payload.path("cosUploadId").asText("");
        if (!cosUploadId.isBlank() && !cosRawKey.isBlank()) {
            cosStorage.abortMultipartUpload(cosRawKey, cosUploadId);
        }
        int deleted = 0;
        if (!cosPrefix.isBlank()) {
            deleted = cosStorage.deletePrefix(cosPrefix);
        }
        Instant now = Instant.now();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(
                "UPDATE user_documents SET status = 'DELETED', version = version + 1, updated_at = ? "
                        + "WHERE doc_id = ? AND owner_user_id = ?")) {
            ps.setTimestamp(1, Timestamp.from(now));
            ps.setString(2, evt.docId);
            ps.setLong(3, evt.ownerUserId);
            ps.executeUpdate();
        } catch (Exception ignored) { }
        markOutboxDone(evt.eventId);
        sseHub.publish(evt.ownerUserId, "DELETED", Map.of(
                "docId", evt.docId, "status", "DELETED", "cosDeletedObjects", deleted
        ));
    }

    // ==================== 2. High-Priority Realtime OCR for Scanned PDFs / Images ====================

    private void processRealtimeOcr(OutboxEvent evt, JsonNode payload) throws Exception {
        String jobId = payload.path("jobId").asText("");
        if (isDocDeleting(evt.docId, evt.ownerUserId)) {
            abortJob(jobId);
            markOutboxDone(evt.eventId);
            return;
        }
        updateJobProgress(jobId, "RUNNING", 15, "正在通过视觉模型执行扫描件加速 OCR");
        sseHub.publish(evt.ownerUserId, "OCR_PROGRESS", Map.of(
                "docId", evt.docId, "progressPct", 15, "stageMessage", "检测到扫描件，正在加速 OCR 解析…"
        ));

        DocRow doc = loadDoc(evt.docId, evt.ownerUserId);
        if (doc == null || "DELETING".equals(doc.status) || "DELETED".equals(doc.status)) {
            abortJob(jobId);
            markOutboxDone(evt.eventId);
            return;
        }

        byte[] rawBytes = cosStorage.getObjectBytes(doc.cosRawKey, UserDocumentIngestionService.MAX_FILE_BYTES);
        DocumentLayoutExtractor.DeepLayoutResult layout = layoutExtractor.extractDeepLayout(doc.fileName, rawBytes, maxVisualUnitsPerDoc);

        StringBuilder ocrAll = new StringBuilder();
        List<DocumentLayoutExtractor.PageText> ocrPages = new ArrayList<>();
        int idx = 0;
        for (var visual : layout.visuals()) {
            if (isDocDeleting(evt.docId, evt.ownerUserId)) {
                abortJob(jobId);
                markOutboxDone(evt.eventId);
                return;
            }
            idx++;
            int pct = 20 + Math.min(55, (idx * 55) / Math.max(1, layout.visuals().size()));
            updateJobProgress(jobId, "RUNNING", pct, "正在 OCR 第 " + visual.pageNum() + " 页");
            sseHub.publish(evt.ownerUserId, "OCR_PROGRESS", Map.of(
                    "docId", evt.docId, "progressPct", pct, "stageMessage", "正在识别第 " + visual.pageNum() + " 页内容…"
            ));
            String pageOcr = visionAnalyzer.ocrPage(visual.jpegBytes(), visual.mimeType(), visual.pageNum());
            if (!pageOcr.isBlank()) {
                ocrPages.add(new DocumentLayoutExtractor.PageText(visual.pageNum(), pageOcr));
                if (ocrAll.length() > 0) ocrAll.append("\n\n");
                ocrAll.append(pageOcr);
            }
        }

        // Re-run domain classifier on OCR'd text so scanned agricultural docs properly enter USER_OVERLAY
        DocumentDomainClassifier.ClassificationResult gate =
                domainClassifier.classify(doc.fileName, ocrAll.toString(), doc.requestedMode);

        String finalTrack = gate.track();
        String finalPrefix = doc.cosPrefix;
        String finalRawKey = doc.cosRawKey;
        if (DocumentDomainClassifier.TRACK_USER_OVERLAY.equals(finalTrack) && !doc.cosPrefix.startsWith("users/")) {
            String targetPrefix = UserDocumentIngestionService.buildUserOverlayPrefix(evt.ownerUserId, evt.docId);
            String targetRawKey = targetPrefix + "raw/" + doc.fileName;
            try {
                cosStorage.copyObject(doc.cosRawKey, targetRawKey);
                cosStorage.deleteObject(doc.cosRawKey);
                finalPrefix = targetPrefix;
                finalRawKey = targetRawKey;
            } catch (Exception ignored) { }
        }

        if (isDocDeleting(evt.docId, evt.ownerUserId)) {
            abortJob(jobId);
            markOutboxDone(evt.eventId);
            return;
        }

        // Persist OCR chunks -> push FAST_READY so user can ask right away
        Instant now = Instant.now();
        List<ChunkRow> ocrChunks = new ArrayList<>();
        int cIdx = 0;
        for (var p : ocrPages) {
            for (String piece : KnowledgeChunker.chunk(p.text(), 1000, 120)) {
                String cid = evt.docId + "-ocr-" + (++cIdx);
                ocrChunks.add(new ChunkRow(cid, evt.docId, evt.ownerUserId, finalTrack, doc.sessionId,
                        gate.cropScope(), "TEXT", null, cIdx, p.pageNum(), piece, sha256Hex(piece), false));
            }
        }

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                insertChunks(conn, ocrChunks, now);
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE user_documents SET track = ?, domain_classification = ?, crop_scope = ?, "
                                + "classification_confidence = ?, classification_reason = ?, cos_prefix = ?, "
                                + "cos_raw_key = ?, status = 'FAST_READY', fast_ready_at = ?, chunk_count = ?, "
                                + "version = version + 1, updated_at = ? "
                                + "WHERE doc_id = ? AND owner_user_id = ? AND status NOT IN ('DELETING','DELETED')")) {
                    ps.setString(1, finalTrack);
                    ps.setString(2, gate.domain());
                    ps.setString(3, gate.cropScope());
                    ps.setDouble(4, gate.confidence());
                    ps.setString(5, truncate(gate.reason(), 250));
                    ps.setString(6, finalPrefix);
                    ps.setString(7, finalRawKey);
                    ps.setTimestamp(8, Timestamp.from(now));
                    ps.setInt(9, ocrChunks.size());
                    ps.setTimestamp(10, Timestamp.from(now));
                    ps.setString(11, evt.docId);
                    ps.setLong(12, evt.ownerUserId);
                    ps.executeUpdate();
                }
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        }

        sseHub.publish(evt.ownerUserId, "FAST_READY", Map.of(
                "docId", evt.docId, "status", "FAST_READY", "track", finalTrack,
                "domainClassification", gate.domain(), "cropScope", gate.cropScope(),
                "message", "扫描件 OCR 已就绪，可立即提问 · 正在后台完成图文对齐与向量索引"
        ));

        // Continue seamlessly into deep multimodal & KG indexing
        runDeepMultimodalPipeline(evt.docId, evt.ownerUserId, jobId, rawBytes, layout, ocrPages, finalTrack, gate.cropScope(), finalPrefix, doc.fileName, doc.sessionId);
        markOutboxDone(evt.eventId);
    }

    // ==================== 3. Deep Lane: BBox Crops + COS + GLM-5.3-flash VLM + Dual Vectors + Overlay KG ====================

    private void processDeepIngest(OutboxEvent evt, JsonNode payload) throws Exception {
        String jobId = payload.path("jobId").asText("");
        if (isDocDeleting(evt.docId, evt.ownerUserId)) {
            abortJob(jobId);
            markOutboxDone(evt.eventId);
            return;
        }
        DocRow doc = loadDoc(evt.docId, evt.ownerUserId);
        if (doc == null || "DELETING".equals(doc.status) || "DELETED".equals(doc.status)) {
            abortJob(jobId);
            markOutboxDone(evt.eventId);
            return;
        }

        updateJobProgress(jobId, "RUNNING", 15, "正在提取文档版面、配图与表格结构");
        updateDocStatusOnly(evt.docId, evt.ownerUserId, "DEEP_PROCESSING");

        byte[] rawBytes = cosStorage.getObjectBytes(doc.cosRawKey, UserDocumentIngestionService.MAX_FILE_BYTES);
        DocumentLayoutExtractor.DeepLayoutResult layout = layoutExtractor.extractDeepLayout(doc.fileName, rawBytes, maxVisualUnitsPerDoc);

        runDeepMultimodalPipeline(evt.docId, evt.ownerUserId, jobId, rawBytes, layout, layout.pageTexts(),
                doc.track, doc.cropScope, doc.cosPrefix, doc.fileName, doc.sessionId);
        markOutboxDone(evt.eventId);
    }

    private void runDeepMultimodalPipeline(
            String docId, Long ownerUserId, String jobId,
            byte[] rawBytes,
            DocumentLayoutExtractor.DeepLayoutResult layout,
            List<DocumentLayoutExtractor.PageText> effectivePages,
            String track, String cropScope, String cosPrefix, String fileName, String sessionId) throws Exception {

        if (isDocDeleting(docId, ownerUserId)) {
            abortJob(jobId);
            return;
        }

        boolean isOverlay = DocumentDomainClassifier.TRACK_USER_OVERLAY.equals(track);
        Instant now = Instant.now();

        // 1. Build clean Deep-Lane text & intact table chunks
        List<ChunkRow> deepChunks = new ArrayList<>();
        List<DocumentLayoutExtractor.ChunkCandidate> linkChunkCandidates = new ArrayList<>();
        int chunkIdx = 0;
        if (effectivePages != null) {
            for (var p : effectivePages) {
                if (p.text() == null || p.text().isBlank()) continue;
                for (String piece : KnowledgeChunker.chunk(p.text(), 1000, 120)) {
                    String cid = docId + "-d-" + (++chunkIdx);
                    deepChunks.add(new ChunkRow(cid, docId, ownerUserId, track, sessionId, cropScope,
                            "TEXT", null, chunkIdx, p.pageNum(), piece, sha256Hex(piece), false));
                    linkChunkCandidates.add(new DocumentLayoutExtractor.ChunkCandidate(cid, p.pageNum(), piece));
                }
            }
        }

        List<MediaRow> mediaRows = new ArrayList<>();
        List<DocumentLayoutExtractor.MediaRefCandidate> linkMediaCandidates = new ArrayList<>();
        List<UserDocumentVectorStore.MediaVectorRow> mediaVecRows = new ArrayList<>();
        List<DocumentVisionAnalyzer.ExtractedEntity> allVlmEntities = new ArrayList<>();
        List<DocumentVisionAnalyzer.ExtractedRelation> allVlmRelations = new ArrayList<>();

        // Preserve intact TABLE units
        if (layout.tables() != null) {
            for (var tbl : layout.tables()) {
                if (tbl.markdown() == null || tbl.markdown().isBlank()) continue;
                String mid = "med-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                String cid = docId + "-t-" + (++chunkIdx);
                String tableContent = (tbl.caption() == null ? "" : tbl.caption() + "\n") + tbl.markdown();
                mediaRows.add(new MediaRow(mid, docId, ownerUserId, track, sessionId, cropScope, "TABLE",
                        tbl.pageNum(), "[0,0,1,1]", tbl.caption(), tableContent, null, null, null, null));
                deepChunks.add(new ChunkRow(cid, docId, ownerUserId, track, sessionId, cropScope,
                        "TABLE", mid, chunkIdx, tbl.pageNum(), tableContent, sha256Hex(tableContent), false));
                linkChunkCandidates.add(new DocumentLayoutExtractor.ChunkCandidate(cid, tbl.pageNum(), tableContent));
                linkMediaCandidates.add(new DocumentLayoutExtractor.MediaRefCandidate(mid, tbl.pageNum(), "TABLE", tbl.caption()));
            }
        }

        // 2. Process visual elements (PHOTO / CHART / DIAGRAM / TABLE screenshots):
        //    upload crop <=1280px to COS derived/figures/, analyze with GLM-5.3-flash, generate 1152d vector + MEDIA_DESC chunk
        int totalVisuals = layout.visuals() == null ? 0 : layout.visuals().size();
        for (int i = 0; i < totalVisuals; i++) {
            if (isDocDeleting(docId, ownerUserId)) {
                abortJob(jobId);
                return;
            }
            var vis = layout.visuals().get(i);
            int pct = 25 + ((i + 1) * 45) / Math.max(1, totalVisuals);
            updateJobProgress(jobId, "RUNNING", pct, "正在解析配图与图表 (" + (i + 1) + "/" + totalVisuals + ")");
            sseHub.publish(ownerUserId, "DEEP_PROGRESS", Map.of(
                    "docId", docId, "progressPct", pct,
                    "stageMessage", "正在解析第 " + vis.pageNum() + " 页配图/图表（" + (i + 1) + "/" + totalVisuals + "）…"
            ));

            String mid = "med-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            String derivedKey = cosPrefix + "derived/figures/" + mid + ".jpg";
            cosStorage.putBytes(derivedKey, vis.jpegBytes(), vis.mimeType());

            // VLM analysis (OpenCode GLM-5.3-flash today, pluggable to local Qwen3-VL-4B later)
            DocumentVisionAnalyzer.MediaAnalysisResult vlm = visionAnalyzer.analyzeMedia(
                    vis.jpegBytes(), vis.mimeType(), vis.caption(), vis.surroundingText(), track);

            String caption = !vlm.caption().isBlank() ? vlm.caption() : vis.caption();
            String bboxJson = String.format("[%.3f,%.3f,%.3f,%.3f]", vis.bbox()[0], vis.bbox()[1], vis.bbox()[2], vis.bbox()[3]);

            mediaRows.add(new MediaRow(mid, docId, ownerUserId, track, sessionId, cropScope, vlm.mediaType(),
                    vis.pageNum(), bboxJson, caption, vlm.detailedDescription(), vlm.structuredDataJson(),
                    derivedKey, vis.width(), vis.height()));
            linkMediaCandidates.add(new DocumentLayoutExtractor.MediaRefCandidate(mid, vis.pageNum(), vlm.mediaType(), caption));

            if (isOverlay) {
                allVlmEntities.addAll(vlm.entities());
                allVlmRelations.addAll(vlm.relations());
            }

            // Build MEDIA_DESC chunk for text semantic space (1024-dim)
            StringBuilder descBuf = new StringBuilder();
            descBuf.append("[").append(vlm.mediaType()).append(" · 第").append(vis.pageNum()).append("页]");
            if (caption != null && !caption.isBlank()) descBuf.append(" ").append(caption);
            if (!vlm.detailedDescription().isBlank()) descBuf.append("\n").append(vlm.detailedDescription());
            if (!vlm.ocrText().isBlank()) descBuf.append("\n图中文字：").append(vlm.ocrText());
            if (vlm.structuredDataJson() != null && !vlm.structuredDataJson().isBlank() && !"{}".equals(vlm.structuredDataJson())) {
                descBuf.append("\n结构化数据：").append(truncate(vlm.structuredDataJson(), 800));
            }
            String mediaDescText = descBuf.toString().trim();
            String descChunkId = docId + "-m-" + (++chunkIdx);
            deepChunks.add(new ChunkRow(descChunkId, docId, ownerUserId, track, sessionId, cropScope,
                    "MEDIA_DESC", mid, chunkIdx, vis.pageNum(), mediaDescText, sha256Hex(mediaDescText), false));

            // Generate 1152-dim multimodal vector (tongyi-embedding-vision-plus)
            // PHOTO: high-purity image + short caption; CHART/DIAGRAM/TABLE: image + caption + section context
            if (multimodalSearch != null && vectorStore.isMilvusAvailable()) {
                String dataUrl = "data:" + vis.mimeType() + ";base64," + Base64.getEncoder().encodeToString(vis.jpegBytes());
                String embText = "PHOTO".equals(vlm.mediaType())
                        ? (caption == null ? "" : caption)
                        : ((caption == null ? "" : caption + " ") + truncate(vlm.detailedDescription(), 240));
                List<Float> vec1152 = multimodalSearch.embedMultimodalVectorSafe(embText, dataUrl);
                if (vec1152 != null && vec1152.size() == UserDocumentVectorStore.VISION_DIM) {
                    mediaVecRows.add(new UserDocumentVectorStore.MediaVectorRow(
                            mid, ownerUserId, track, sessionId, docId, vlm.mediaType(), cropScope,
                            vis.pageNum(), derivedKey, vec1152
                    ));
                }
            }
        }

        if (isDocDeleting(docId, ownerUserId)) {
            abortJob(jobId);
            return;
        }

        // 3. Link text chunks <-> media units (regex refs + caption proximity + same-page + self MEDIA_DESC)
        List<DocumentLayoutExtractor.ChunkMediaLinkCandidate> links = new ArrayList<>(
                layoutExtractor.linkChunksToMedia(linkChunkCandidates, linkMediaCandidates));
        for (ChunkRow c : deepChunks) {
            if (c.mediaId != null && !c.mediaId.isBlank()) {
                links.add(new DocumentLayoutExtractor.ChunkMediaLinkCandidate(c.chunkId, c.mediaId, "MEDIA_DESC_SELF"));
            }
        }

        // 4. Persist deep chunks, media units, and links atomically, and clean up fast-lane temp chunks
        updateJobProgress(jobId, "RUNNING", 75, "正在写入图文映射与双空间向量索引");
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                if (isDocDeleting(conn, docId, ownerUserId)) {
                    conn.rollback();
                    abortJob(jobId);
                    return;
                }
                insertMediaUnits(conn, mediaRows, now);
                if (!deepChunks.isEmpty()) {
                    // Delete fast-lane duplicate text chunks and replace with complete deep chunks
                    try (PreparedStatement del = conn.prepareStatement(
                            "DELETE FROM user_doc_chunks WHERE doc_id = ? AND owner_user_id = ? AND is_fast_lane = TRUE")) {
                        del.setString(1, docId);
                        del.setLong(2, ownerUserId);
                        del.executeUpdate();
                    }
                    insertChunks(conn, deepChunks, now);
                }
                insertChunkMediaLinks(conn, docId, ownerUserId, links, now);
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        }

        // 5. Dual Vector Space Milvus Writes (1024-dim text/MEDIA_DESC + 1152-dim visual media)
        if (vectorStore.isMilvusAvailable()) {
            if (!mediaVecRows.isEmpty()) {
                vectorStore.upsertUserMediaVectors(mediaVecRows);
            }
            if (!deepChunks.isEmpty()) {
                List<String> texts = deepChunks.stream().map(c -> c.content).toList();
                List<List<Float>> embeddings = vectorStore.embedTextsBatchSafe(texts);
                List<UserDocumentVectorStore.TextVectorRow> textVecRows = new ArrayList<>();
                for (int i = 0; i < deepChunks.size() && i < embeddings.size(); i++) {
                    List<Float> vec = embeddings.get(i);
                    if (vec == null) continue;
                    ChunkRow c = deepChunks.get(i);
                    textVecRows.add(new UserDocumentVectorStore.TextVectorRow(
                            c.chunkId, ownerUserId, track, sessionId, docId, cropScope,
                            c.unitType, c.mediaId, c.pageNum, c.contentHash, vec
                    ));
                }
                if (isOverlay) {
                    vectorStore.upsertOverlayTextChunks(textVecRows);
                } else {
                    vectorStore.upsertSessionTextChunks(textVecRows);
                }
            }
        }

        if (isDocDeleting(docId, ownerUserId)) {
            vectorStore.deleteByDoc(docId, ownerUserId);
            abortJob(jobId);
            return;
        }

        // 6. Overlay KG Indexing ONLY for AGRI_RELEVANT (USER_OVERLAY) — NEVER for SESSION_ONLY!
        int kgAttrs = 0;
        int kgEdges = 0;
        int kgMediaLinks = 0;
        if (isOverlay) {
            updateJobProgress(jobId, "RUNNING", 90, "正在增量构建个人农事叠加知识图谱");
            List<UserOverlayKnowledgeGraphService.ChunkInput> kgChunks = deepChunks.stream()
                    .map(c -> new UserOverlayKnowledgeGraphService.ChunkInput(c.chunkId, c.pageNum, c.content))
                    .toList();
            List<UserOverlayKnowledgeGraphService.MediaInput> kgMedia = mediaRows.stream()
                    .map(m -> new UserOverlayKnowledgeGraphService.MediaInput(m.mediaId, m.mediaType, m.caption, m.description))
                    .toList();
            var kgSummary = overlayKg.indexDocumentToOverlayKg(
                    docId, ownerUserId, fileName, kgChunks, kgMedia, allVlmEntities, allVlmRelations);
            kgAttrs = kgSummary.entityAttributions();
            kgEdges = kgSummary.edgeAttributions();
            kgMediaLinks = kgSummary.mediaLinks();
        }

        // 7. Finalize status & push SSE completion event
        String finalStatus = isOverlay ? "OVERLAY_INDEXED" : "MEDIA_AND_KG_READY";
        Instant doneAt = Instant.now();
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(
                "UPDATE user_documents SET status = ?, deep_ready_at = ?, chunk_count = ?, media_count = ?, "
                        + "version = version + 1, updated_at = ? "
                        + "WHERE doc_id = ? AND owner_user_id = ? AND status NOT IN ('DELETING','DELETED')")) {
            ps.setString(1, finalStatus);
            ps.setTimestamp(2, Timestamp.from(doneAt));
            ps.setInt(3, deepChunks.size());
            ps.setInt(4, mediaRows.size());
            ps.setTimestamp(5, Timestamp.from(doneAt));
            ps.setString(6, docId);
            ps.setLong(7, ownerUserId);
            ps.executeUpdate();
        }
        updateJobProgress(jobId, "COMPLETED", 100, isOverlay ? "已完成图文对齐与个人农事知识图谱升级" : "已完成会话文档图文解析");

        Map<String, Object> docView = ingestionService.getDocumentSummary(ownerUserId, docId);
        sseHub.publish(ownerUserId, finalStatus, Map.of(
                "docId", docId,
                "status", finalStatus,
                "track", track,
                "chunkCount", deepChunks.size(),
                "mediaCount", mediaRows.size(),
                "kgAttributions", kgAttrs,
                "kgEdges", kgEdges,
                "kgMediaLinks", kgMediaLinks,
                "message", isOverlay ? "已完成图文与农事知识图谱升级" : "图文图表已就绪（仅当前会话）",
                "document", docView == null ? Map.of("docId", docId, "status", finalStatus) : docView
        ));
    }

    // ==================== DB Helpers ====================

    private List<OutboxEvent> claimDueOutboxEvents(int limit) throws Exception {
        List<OutboxEvent> events = new ArrayList<>();
        Instant now = Instant.now();
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                String select = "SELECT event_id, doc_id, owner_user_id, event_type, payload_json, priority, attempts "
                        + "FROM doc_outbox_events WHERE status = 'PENDING' AND next_retry_at <= ? "
                        + "ORDER BY priority DESC, created_at ASC LIMIT " + limit;
                try (PreparedStatement ps = conn.prepareStatement(select)) {
                    ps.setTimestamp(1, Timestamp.from(now));
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            events.add(new OutboxEvent(
                                    rs.getString("event_id"), rs.getString("doc_id"), rs.getLong("owner_user_id"),
                                    rs.getString("event_type"), rs.getString("payload_json"),
                                    rs.getInt("priority"), rs.getInt("attempts")));
                        }
                    }
                }
                for (OutboxEvent evt : events) {
                    try (PreparedStatement up = conn.prepareStatement(
                            "UPDATE doc_outbox_events SET status = 'PROCESSING', updated_at = ? WHERE event_id = ? AND status = 'PENDING'")) {
                        up.setTimestamp(1, Timestamp.from(now));
                        up.setString(2, evt.eventId);
                        up.executeUpdate();
                    }
                }
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        }
        return events;
    }

    private void markOutboxDone(String eventId) {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "UPDATE doc_outbox_events SET status = 'DONE', updated_at = ? WHERE event_id = ?")) {
            ps.setTimestamp(1, Timestamp.from(Instant.now()));
            ps.setString(2, eventId);
            ps.executeUpdate();
        } catch (Exception ignored) { }
    }

    private void scheduleOutboxRetry(OutboxEvent evt, String error) {
        int nextAttempt = evt.attempts + 1;
        int maxAttempts = "COS_DELETE_PREFIX".equals(evt.eventType) ? 6 : 3;
        boolean exhausted = nextAttempt >= maxAttempts;
        Instant nextRetry = Instant.now().plusSeconds((long) Math.min(300, Math.pow(2, nextAttempt) * 5));
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "UPDATE doc_outbox_events SET status = ?, attempts = ?, next_retry_at = ?, last_error = ?, updated_at = ? WHERE event_id = ?")) {
            ps.setString(1, exhausted ? "FAILED" : "PENDING");
            ps.setInt(2, nextAttempt);
            ps.setTimestamp(3, Timestamp.from(nextRetry));
            ps.setString(4, truncate(error, 500));
            ps.setTimestamp(5, Timestamp.from(Instant.now()));
            ps.setString(6, evt.eventId);
            ps.executeUpdate();
        } catch (Exception ignored) { }
        if (exhausted && !"COS_DELETE_PREFIX".equals(evt.eventType)) {
            sseHub.publish(evt.ownerUserId, "FAILED", Map.of(
                    "docId", evt.docId, "status", "FAILED", "error", truncate(error, 200)
            ));
        }
    }

    private void updateJobProgress(String jobId, String status, int pct, String stageMessage) {
        if (jobId == null || jobId.isBlank()) return;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "UPDATE doc_ingest_jobs SET status = ?, progress_pct = ?, stage_message = ?, updated_at = ? WHERE job_id = ? AND status != 'DELETING'")) {
            ps.setString(1, status);
            ps.setInt(2, pct);
            ps.setString(3, truncate(stageMessage, 250));
            ps.setTimestamp(4, Timestamp.from(Instant.now()));
            ps.setString(5, jobId);
            ps.executeUpdate();
        } catch (Exception ignored) { }
    }

    private void abortJob(String jobId) {
        if (jobId == null || jobId.isBlank()) return;
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "UPDATE doc_ingest_jobs SET status = 'ABORTED', stage_message = '文档已删除，任务主动中止', updated_at = ? WHERE job_id = ?")) {
            ps.setTimestamp(1, Timestamp.from(Instant.now()));
            ps.setString(2, jobId);
            ps.executeUpdate();
        } catch (Exception ignored) { }
    }

    private void updateDocStatusOnly(String docId, Long ownerUserId, String status) {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "UPDATE user_documents SET status = ?, updated_at = ? WHERE doc_id = ? AND owner_user_id = ? AND status NOT IN ('DELETING','DELETED')")) {
            ps.setString(1, status);
            ps.setTimestamp(2, Timestamp.from(Instant.now()));
            ps.setString(3, docId);
            ps.setLong(4, ownerUserId);
            ps.executeUpdate();
        } catch (Exception ignored) { }
    }

    private boolean isDocDeleting(String docId, Long ownerUserId) {
        try (Connection c = dataSource.getConnection()) {
            return isDocDeleting(c, docId, ownerUserId);
        } catch (Exception ex) {
            return false;
        }
    }

    private boolean isDocDeleting(Connection conn, String docId, Long ownerUserId) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT status FROM user_documents WHERE doc_id = ? AND owner_user_id = ?")) {
            ps.setString(1, docId);
            ps.setLong(2, ownerUserId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return true;
                String st = rs.getString(1);
                return "DELETING".equals(st) || "DELETED".equals(st);
            }
        }
    }

    private DocRow loadDoc(String docId, Long ownerUserId) throws Exception {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT doc_id, owner_user_id, session_id, file_name, track, requested_mode, crop_scope, cos_prefix, cos_raw_key, status "
                        + "FROM user_documents WHERE doc_id = ? AND owner_user_id = ?")) {
            ps.setString(1, docId);
            ps.setLong(2, ownerUserId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new DocRow(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9), rs.getString(10));
            }
        }
    }

    private void insertChunks(Connection conn, List<ChunkRow> chunks, Instant now) throws Exception {
        if (chunks.isEmpty()) return;
        String sql = "INSERT INTO user_doc_chunks (chunk_id, doc_id, owner_user_id, scope, session_id, crop_scope, "
                + "unit_type, media_id, chunk_index, page_num, content, content_hash, is_fast_lane, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (ChunkRow c : chunks) {
                ps.setString(1, c.chunkId);
                ps.setString(2, c.docId);
                ps.setLong(3, c.ownerUserId);
                ps.setString(4, c.scope);
                ps.setString(5, c.sessionId);
                ps.setString(6, c.cropScope);
                ps.setString(7, c.unitType);
                ps.setString(8, c.mediaId);
                ps.setInt(9, c.chunkIndex);
                ps.setInt(10, c.pageNum);
                ps.setString(11, c.content);
                ps.setString(12, c.contentHash);
                ps.setBoolean(13, c.isFastLane);
                ps.setTimestamp(14, Timestamp.from(now));
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void insertMediaUnits(Connection conn, List<MediaRow> units, Instant now) throws Exception {
        if (units.isEmpty()) return;
        String sql = "INSERT INTO doc_media_units (media_id, doc_id, owner_user_id, scope, session_id, crop_scope, "
                + "media_type, page_num, bbox_json, caption_text, detailed_description, structured_data_json, "
                + "cos_key, width, height, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (MediaRow m : units) {
                ps.setString(1, m.mediaId);
                ps.setString(2, m.docId);
                ps.setLong(3, m.ownerUserId);
                ps.setString(4, m.scope);
                ps.setString(5, m.sessionId);
                ps.setString(6, m.cropScope);
                ps.setString(7, m.mediaType);
                ps.setInt(8, m.pageNum);
                ps.setString(9, m.bboxJson);
                ps.setString(10, m.caption);
                ps.setString(11, m.description);
                ps.setString(12, m.structuredDataJson);
                ps.setString(13, m.cosKey);
                if (m.width != null) ps.setInt(14, m.width); else ps.setNull(14, java.sql.Types.INTEGER);
                if (m.height != null) ps.setInt(15, m.height); else ps.setNull(15, java.sql.Types.INTEGER);
                ps.setTimestamp(16, Timestamp.from(now));
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void insertChunkMediaLinks(Connection conn, String docId, Long ownerUserId,
                                       List<DocumentLayoutExtractor.ChunkMediaLinkCandidate> links, Instant now) throws Exception {
        if (links.isEmpty()) return;
        String sql = "INSERT INTO doc_chunk_media_links (link_id, doc_id, owner_user_id, chunk_id, media_id, link_type, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)";
        Map<String, DocumentLayoutExtractor.ChunkMediaLinkCandidate> dedup = new LinkedHashMap<>();
        for (var l : links) dedup.putIfAbsent(l.chunkId() + "|" + l.mediaId(), l);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (var l : dedup.values()) {
                ps.setString(1, "cml-" + UUID.randomUUID().toString().replace("-", "").substring(0, 18));
                ps.setString(2, docId);
                ps.setLong(3, ownerUserId);
                ps.setString(4, l.chunkId());
                ps.setString(5, l.mediaId());
                ps.setString(6, l.linkType());
                ps.setTimestamp(7, Timestamp.from(now));
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static String sha256Hex(String text) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception ex) {
            return Integer.toHexString((text == null ? "" : text).hashCode());
        }
    }

    private String truncate(String s, int max) { return s == null ? "" : (s.length() <= max ? s : s.substring(0, max)); }

    @PreDestroy
    public void shutdown() {
        stopped = true;
        poller.shutdownNow();
        realtimePool.shutdownNow();
        deepPool.shutdownNow();
    }

    public record OutboxEvent(String eventId, String docId, Long ownerUserId, String eventType,
                              String payloadJson, int priority, int attempts) {}

    private record DocRow(String docId, Long ownerUserId, String sessionId, String fileName, String track,
                          String requestedMode, String cropScope, String cosPrefix, String cosRawKey, String status) {}

    private record ChunkRow(String chunkId, String docId, Long ownerUserId, String scope, String sessionId,
                            String cropScope, String unitType, String mediaId, int chunkIndex, int pageNum,
                            String content, String contentHash, boolean isFastLane) {}

    private record MediaRow(String mediaId, String docId, Long ownerUserId, String scope, String sessionId,
                            String cropScope, String mediaType, int pageNum, String bboxJson, String caption,
                            String description, String structuredDataJson, String cosKey, Integer width, Integer height) {}
}
