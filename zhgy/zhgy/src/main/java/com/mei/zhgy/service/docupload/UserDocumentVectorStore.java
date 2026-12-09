package com.mei.zhgy.service.docupload;

import com.mei.zhgy.service.ai.EmbeddingProvider;
import com.mei.zhgy.service.knowledge.KnowledgeBm25;
import com.mei.zhgy.service.knowledge.KnowledgeEmbeddingProvider;
import com.mei.zhgy.service.storage.TencentCosStorageService;
import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.DataType;
import io.milvus.grpc.MutationResult;
import io.milvus.grpc.SearchResults;
import io.milvus.param.IndexType;
import io.milvus.param.MetricType;
import io.milvus.param.R;
import io.milvus.param.RpcStatus;
import io.milvus.param.collection.CreateCollectionParam;
import io.milvus.param.collection.FieldType;
import io.milvus.param.collection.HasCollectionParam;
import io.milvus.param.collection.LoadCollectionParam;
import io.milvus.param.dml.DeleteParam;
import io.milvus.param.dml.InsertParam;
import io.milvus.param.dml.SearchParam;
import io.milvus.param.index.CreateIndexParam;
import io.milvus.response.SearchResultsWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Isolated Dual-Vector Store for User Uploaded Documents:
 * 1) farmap_user_overlay_chunks_qwen3_v1 (1024d COSINE, USER_OVERLAY text + MEDIA_DESC)
 * 2) farmap_session_temp_chunks          (1024d COSINE, SESSION_ONLY text + MEDIA_DESC, strict session_id filter)
 * 3) farmap_user_doc_media_v1            (1152d COSINE, user document PHOTO/CHART/DIAGRAM/TABLE images)
 *
 * System collections (farmap_knowledge_chunks_qwen3_v1 and farmap_reference_images_v1)
 * are NEVER written to or deleted from by this service.
 * Includes full MySQL BM25/metadata fallback when Milvus is unavailable.
 */
@Service
public class UserDocumentVectorStore {
    private static final Logger log = LoggerFactory.getLogger(UserDocumentVectorStore.class);

    public static final String USER_OVERLAY_TEXT_COLLECTION = "farmap_user_overlay_chunks_qwen3_v1";
    public static final String SESSION_TEMP_COLLECTION = "farmap_session_temp_chunks";
    public static final String USER_DOC_MEDIA_COLLECTION = "farmap_user_doc_media_v1";
    public static final int TEXT_DIM = 1024;
    public static final int VISION_DIM = 1152;

    private final DataSource dataSource;
    private final MilvusServiceClient milvus;
    private final KnowledgeEmbeddingProvider textEmbedder;
    private final TencentCosStorageService cosStorage;
    private final UserDocumentSchemaInitializer schema;
    private final Set<String> readyCollections = ConcurrentHashMap.newKeySet();

    @Value("${farmap.knowledge.lexical-degraded-min-score:0.20}")
    private double lexicalDegradedMinScore = 0.20;

    @Autowired
    public UserDocumentVectorStore(
            @Autowired(required = false) DataSource dataSource,
            @Autowired(required = false) MilvusServiceClient milvus,
            @Autowired(required = false) KnowledgeEmbeddingProvider textEmbedder,
            @Autowired(required = false) TencentCosStorageService cosStorage,
            UserDocumentSchemaInitializer schema) {
        this.dataSource = dataSource;
        this.milvus = milvus;
        this.textEmbedder = textEmbedder;
        this.cosStorage = cosStorage;
        this.schema = schema;
    }

    public boolean isMilvusAvailable() {
        return milvus != null;
    }

    public List<Float> embedTextSafe(String text) {
        if (text == null || text.isBlank() || textEmbedder == null || !textEmbedder.configured()) {
            return null;
        }
        try {
            EmbeddingProvider.EmbeddingResult res = textEmbedder.embedText(text);
            return (res != null && res.getVector() != null && res.getVector().size() == TEXT_DIM) ? res.getVector() : null;
        } catch (Exception ex) {
            log.debug("User doc text embedding failed: {}", ex.getMessage());
            return null;
        }
    }

    public List<List<Float>> embedTextsBatchSafe(List<String> texts) {
        if (texts == null || texts.isEmpty() || textEmbedder == null || !textEmbedder.configured()) {
            return Collections.nCopies(texts == null ? 0 : texts.size(), null);
        }
        try {
            List<EmbeddingProvider.EmbeddingResult> results = textEmbedder.embedTexts(texts);
            List<List<Float>> out = new ArrayList<>(results.size());
            for (EmbeddingProvider.EmbeddingResult r : results) {
                out.add(r != null && r.getVector() != null && r.getVector().size() == TEXT_DIM ? r.getVector() : null);
            }
            return out;
        } catch (Exception ex) {
            log.warn("Batch user doc text embedding failed: {}", ex.getMessage());
            return Collections.nCopies(texts.size(), null);
        }
    }

    // ==================== Inserts ====================

    public void upsertOverlayTextChunks(List<TextVectorRow> rows) {
        if (rows == null || rows.isEmpty() || milvus == null) return;
        if (!ensureOverlayTextCollection()) return;
        List<TextVectorRow> valid = rows.stream().filter(r -> r.vector() != null && r.vector().size() == TEXT_DIM).toList();
        if (valid.isEmpty()) return;
        try {
            List<InsertParam.Field> fields = List.of(
                    new InsertParam.Field("chunk_id", valid.stream().map(TextVectorRow::chunkId).toList()),
                    new InsertParam.Field("vector", valid.stream().map(TextVectorRow::vector).toList()),
                    new InsertParam.Field("owner_user_id", valid.stream().map(TextVectorRow::ownerUserId).toList()),
                    new InsertParam.Field("scope", valid.stream().map(r -> safe(r.scope(), "USER_OVERLAY")).toList()),
                    new InsertParam.Field("doc_id", valid.stream().map(TextVectorRow::docId).toList()),
                    new InsertParam.Field("crop_scope", valid.stream().map(r -> safe(r.cropScope(), "plum")).toList()),
                    new InsertParam.Field("unit_type", valid.stream().map(r -> safe(r.unitType(), "TEXT")).toList()),
                    new InsertParam.Field("media_id", valid.stream().map(r -> safe(r.mediaId(), "")).toList()),
                    new InsertParam.Field("page_num", valid.stream().map(r -> (long) r.pageNum()).toList()),
                    new InsertParam.Field("content_hash", valid.stream().map(r -> safe(r.contentHash(), "")).toList())
            );
            R<MutationResult> res = milvus.insert(InsertParam.newBuilder()
                    .withCollectionName(USER_OVERLAY_TEXT_COLLECTION).withFields(fields).build());
            if (res == null || res.getStatus() != R.Status.Success.getCode()) {
                log.warn("Insert into {} failed: {}", USER_OVERLAY_TEXT_COLLECTION, res == null ? "null" : res.getMessage());
            }
        } catch (Exception ex) {
            log.warn("Insert into {} exception: {}", USER_OVERLAY_TEXT_COLLECTION, ex.getMessage());
        }
    }

    public void upsertSessionTextChunks(List<TextVectorRow> rows) {
        if (rows == null || rows.isEmpty() || milvus == null) return;
        if (!ensureSessionTempCollection()) return;
        List<TextVectorRow> valid = rows.stream().filter(r -> r.vector() != null && r.vector().size() == TEXT_DIM).toList();
        if (valid.isEmpty()) return;
        try {
            List<InsertParam.Field> fields = List.of(
                    new InsertParam.Field("chunk_id", valid.stream().map(TextVectorRow::chunkId).toList()),
                    new InsertParam.Field("vector", valid.stream().map(TextVectorRow::vector).toList()),
                    new InsertParam.Field("owner_user_id", valid.stream().map(TextVectorRow::ownerUserId).toList()),
                    new InsertParam.Field("session_id", valid.stream().map(r -> safe(r.sessionId(), "")).toList()),
                    new InsertParam.Field("doc_id", valid.stream().map(TextVectorRow::docId).toList()),
                    new InsertParam.Field("unit_type", valid.stream().map(r -> safe(r.unitType(), "TEXT")).toList()),
                    new InsertParam.Field("media_id", valid.stream().map(r -> safe(r.mediaId(), "")).toList()),
                    new InsertParam.Field("page_num", valid.stream().map(r -> (long) r.pageNum()).toList()),
                    new InsertParam.Field("content_hash", valid.stream().map(r -> safe(r.contentHash(), "")).toList())
            );
            R<MutationResult> res = milvus.insert(InsertParam.newBuilder()
                    .withCollectionName(SESSION_TEMP_COLLECTION).withFields(fields).build());
            if (res == null || res.getStatus() != R.Status.Success.getCode()) {
                log.warn("Insert into {} failed: {}", SESSION_TEMP_COLLECTION, res == null ? "null" : res.getMessage());
            }
        } catch (Exception ex) {
            log.warn("Insert into {} exception: {}", SESSION_TEMP_COLLECTION, ex.getMessage());
        }
    }

    public void upsertUserMediaVectors(List<MediaVectorRow> rows) {
        if (rows == null || rows.isEmpty() || milvus == null) return;
        if (!ensureUserMediaCollection()) return;
        List<MediaVectorRow> valid = rows.stream().filter(r -> r.embedding() != null && r.embedding().size() == VISION_DIM).toList();
        if (valid.isEmpty()) return;
        try {
            List<InsertParam.Field> fields = List.of(
                    new InsertParam.Field("media_id", valid.stream().map(MediaVectorRow::mediaId).toList()),
                    new InsertParam.Field("embedding", valid.stream().map(MediaVectorRow::embedding).toList()),
                    new InsertParam.Field("owner_user_id", valid.stream().map(MediaVectorRow::ownerUserId).toList()),
                    new InsertParam.Field("scope", valid.stream().map(r -> safe(r.scope(), "USER_OVERLAY")).toList()),
                    new InsertParam.Field("session_id", valid.stream().map(r -> safe(r.sessionId(), "")).toList()),
                    new InsertParam.Field("doc_id", valid.stream().map(MediaVectorRow::docId).toList()),
                    new InsertParam.Field("media_type", valid.stream().map(r -> safe(r.mediaType(), "PHOTO")).toList()),
                    new InsertParam.Field("crop_scope", valid.stream().map(r -> safe(r.cropScope(), "none")).toList()),
                    new InsertParam.Field("page_num", valid.stream().map(r -> (long) r.pageNum()).toList()),
                    new InsertParam.Field("cos_key", valid.stream().map(r -> safe(r.cosKey(), "")).toList())
            );
            R<MutationResult> res = milvus.insert(InsertParam.newBuilder()
                    .withCollectionName(USER_DOC_MEDIA_COLLECTION).withFields(fields).build());
            if (res == null || res.getStatus() != R.Status.Success.getCode()) {
                log.warn("Insert into {} failed: {}", USER_DOC_MEDIA_COLLECTION, res == null ? "null" : res.getMessage());
            }
        } catch (Exception ex) {
            log.warn("Insert into {} exception: {}", USER_DOC_MEDIA_COLLECTION, ex.getMessage());
        }
    }

    // ==================== Searches ====================

    /**
     * Searches user's USER_OVERLAY agricultural text + MEDIA_DESC chunks (Milvus dense + MySQL BM25 RRF fusion).
     * Strictly filtered by owner_user_id == ownerUserId and scope == 'USER_OVERLAY'.
     */
    public List<UserChunkHit> searchUserOverlayText(Long ownerUserId, String query, String cropScope, int topK) {
        if (ownerUserId == null || query == null || query.isBlank()) return List.of();
        int limit = Math.max(1, Math.min(20, topK));
        Map<String, UserChunkHit> denseMap = new LinkedHashMap<>();

        // 1. Dense Milvus search
        if (milvus != null && ensureOverlayTextCollection()) {
            List<Float> qVec = embedTextSafe(query);
            if (qVec != null) {
                String expr = "owner_user_id == " + ownerUserId + " && scope == \"USER_OVERLAY\"";
                if (cropScope != null && !cropScope.isBlank() && !"all".equalsIgnoreCase(cropScope)) {
                    String safeCrop = sanitizeExpr(cropScope);
                    expr += " && (crop_scope == \"" + safeCrop + "\" || crop_scope == \"general_agri\")";
                }
                try {
                    R<SearchResults> res = milvus.search(SearchParam.newBuilder()
                            .withCollectionName(USER_OVERLAY_TEXT_COLLECTION)
                            .withMetricType(MetricType.COSINE)
                            .withTopK(Math.max(10, limit * 2))
                            .withVectors(List.of(qVec))
                            .withVectorFieldName("vector")
                            .withExpr(expr)
                            .withOutFields(List.of("chunk_id", "doc_id", "unit_type", "media_id", "page_num", "crop_scope"))
                            .withParams("{\"nprobe\": 10}")
                            .build());
                    if (res != null && res.getStatus() == R.Status.Success.getCode() && res.getData() != null) {
                        SearchResultsWrapper wrapper = new SearchResultsWrapper(res.getData().getResults());
                        List<SearchResultsWrapper.IDScore> idScores = wrapper.getIDScore(0);
                        List<String> ids = new ArrayList<>();
                        Map<String, Double> scoreById = new LinkedHashMap<>();
                        for (SearchResultsWrapper.IDScore s : idScores) {
                            String cid = s.getStrID();
                            if (cid != null && s.getScore() >= 0.38) {
                                ids.add(cid);
                                scoreById.put(cid, (double) s.getScore());
                            }
                        }
                        for (UserChunkHit h : loadChunksByIds(ownerUserId, ids)) {
                            h.vectorScore = scoreById.getOrDefault(h.chunkId, 0.0);
                            denseMap.put(h.chunkId, h);
                        }
                    }
                } catch (Exception ex) {
                    log.debug("Milvus search on {} failed, falling back to MySQL BM25: {}", USER_OVERLAY_TEXT_COLLECTION, ex.getMessage());
                }
            }
        }

        // 2. MySQL BM25 lexical search (always augments & serves as full fallback when Milvus is offline)
        List<UserChunkHit> lexical = searchMysqlBm25(ownerUserId, "USER_OVERLAY", null, cropScope, query, Math.max(10, limit * 2));

        // 3. Fuse via RRF
        return fuseChunkHits(new ArrayList<>(denseMap.values()), lexical, limit);
    }

    /**
     * Searches SESSION_ONLY documents strictly isolated to (ownerUserId, sessionId).
     * Never returns documents from other sessions or other users.
     */
    public List<UserChunkHit> searchSessionText(Long ownerUserId, String sessionId, String query, int topK) {
        if (ownerUserId == null || sessionId == null || sessionId.isBlank()) return List.of();
        int limit = Math.max(1, Math.min(20, topK));
        String cleanQuery = query == null ? "" : query.trim();
        Map<String, UserChunkHit> denseMap = new LinkedHashMap<>();

        if (!cleanQuery.isEmpty() && milvus != null && ensureSessionTempCollection()) {
            List<Float> qVec = embedTextSafe(cleanQuery);
            if (qVec != null) {
                String expr = "owner_user_id == " + ownerUserId + " && session_id == \"" + sanitizeExpr(sessionId) + "\"";
                try {
                    R<SearchResults> res = milvus.search(SearchParam.newBuilder()
                            .withCollectionName(SESSION_TEMP_COLLECTION)
                            .withMetricType(MetricType.COSINE)
                            .withTopK(Math.max(10, limit * 2))
                            .withVectors(List.of(qVec))
                            .withVectorFieldName("vector")
                            .withExpr(expr)
                            .withOutFields(List.of("chunk_id", "doc_id", "unit_type", "media_id", "page_num"))
                            .withParams("{\"nprobe\": 10}")
                            .build());
                    if (res != null && res.getStatus() == R.Status.Success.getCode() && res.getData() != null) {
                        SearchResultsWrapper wrapper = new SearchResultsWrapper(res.getData().getResults());
                        List<SearchResultsWrapper.IDScore> idScores = wrapper.getIDScore(0);
                        List<String> ids = new ArrayList<>();
                        Map<String, Double> scoreById = new LinkedHashMap<>();
                        for (SearchResultsWrapper.IDScore s : idScores) {
                            String cid = s.getStrID();
                            if (cid != null && s.getScore() >= 0.30) {
                                ids.add(cid);
                                scoreById.put(cid, (double) s.getScore());
                            }
                        }
                        for (UserChunkHit h : loadChunksByIds(ownerUserId, ids)) {
                            if (sessionId.equals(h.sessionId)) {
                                h.vectorScore = scoreById.getOrDefault(h.chunkId, 0.0);
                                denseMap.put(h.chunkId, h);
                            }
                        }
                    }
                } catch (Exception ex) {
                    log.debug("Milvus search on {} failed, using MySQL fallback: {}", SESSION_TEMP_COLLECTION, ex.getMessage());
                }
            }
        }

        List<UserChunkHit> lexical = searchMysqlBm25(ownerUserId, "SESSION_ONLY", sessionId, null, cleanQuery, Math.max(10, limit * 2));
        return fuseChunkHits(new ArrayList<>(denseMap.values()), lexical, limit);
    }

    /**
     * Searches farmap_user_doc_media_v1 (1152-dim COSINE) with strict isolation filter:
     * owner_user_id == {userId} && (scope == "USER_OVERLAY" || (scope == "SESSION_ONLY" && session_id == "{sessionId}"))
     */
    public List<UserMediaHit> searchUserDocMedia(Long ownerUserId, String sessionId, List<Float> vector1152,
                                                 String cropScope, boolean includeSessionOnly,
                                                 List<String> mediaTypes, int topK) {
        if (ownerUserId == null || vector1152 == null || vector1152.size() != VISION_DIM || milvus == null) {
            return List.of();
        }
        if (!ensureUserMediaCollection()) return List.of();
        int limit = Math.max(1, Math.min(12, topK));

        StringBuilder expr = new StringBuilder();
        expr.append("owner_user_id == ").append(ownerUserId).append(" && (");
        if (includeSessionOnly && sessionId != null && !sessionId.isBlank()) {
            expr.append("(scope == \"USER_OVERLAY\"");
            if (cropScope != null && !cropScope.isBlank() && !"all".equalsIgnoreCase(cropScope)) {
                String sc = sanitizeExpr(cropScope);
                expr.append(" && (crop_scope == \"").append(sc).append("\" || crop_scope == \"general_agri\")");
            }
            expr.append(") || (scope == \"SESSION_ONLY\" && session_id == \"").append(sanitizeExpr(sessionId)).append("\")");
        } else {
            expr.append("scope == \"USER_OVERLAY\"");
            if (cropScope != null && !cropScope.isBlank() && !"all".equalsIgnoreCase(cropScope)) {
                String sc = sanitizeExpr(cropScope);
                expr.append(" && (crop_scope == \"").append(sc).append("\" || crop_scope == \"general_agri\")");
            }
        }
        expr.append(")");

        if (mediaTypes != null && !mediaTypes.isEmpty()) {
            List<String> quoted = mediaTypes.stream()
                    .filter(s -> s != null && !s.isBlank())
                    .map(s -> "\"" + sanitizeExpr(s.toUpperCase()) + "\"")
                    .toList();
            if (!quoted.isEmpty()) {
                expr.append(" && media_type in [").append(String.join(", ", quoted)).append("]");
            }
        }

        try {
            R<SearchResults> res = milvus.search(SearchParam.newBuilder()
                    .withCollectionName(USER_DOC_MEDIA_COLLECTION)
                    .withMetricType(MetricType.COSINE)
                    .withTopK(limit)
                    .withVectors(List.of(vector1152))
                    .withVectorFieldName("embedding")
                    .withExpr(expr.toString())
                    .withOutFields(List.of("media_id", "doc_id", "scope", "session_id", "media_type", "crop_scope", "page_num", "cos_key"))
                    .withParams("{\"nprobe\": 10}")
                    .build());
            if (res == null || res.getStatus() != R.Status.Success.getCode() || res.getData() == null) {
                return List.of();
            }
            SearchResultsWrapper wrapper = new SearchResultsWrapper(res.getData().getResults());
            List<SearchResultsWrapper.IDScore> idScores = wrapper.getIDScore(0);
            List<String> ids = new ArrayList<>();
            Map<String, Double> scores = new LinkedHashMap<>();
            for (SearchResultsWrapper.IDScore s : idScores) {
                String mid = s.getStrID();
                if (mid != null) {
                    ids.add(mid);
                    scores.put(mid, Math.round(s.getScore() * 10000.0) / 10000.0);
                }
            }
            Map<String, UserMediaHit> details = loadMediaMapByIds(ownerUserId, ids);
            List<UserMediaHit> out = new ArrayList<>();
            for (String mid : ids) {
                UserMediaHit hit = details.get(mid);
                if (hit != null) {
                    hit.score = scores.getOrDefault(mid, 0.0);
                    out.add(hit);
                }
            }
            return out;
        } catch (Exception ex) {
            log.debug("Milvus search on {} failed: {}", USER_DOC_MEDIA_COLLECTION, ex.getMessage());
            return List.of();
        }
    }

    // ==================== Deletes ====================

    public void deleteByDoc(String docId, Long ownerUserId) {
        if (milvus == null || docId == null || docId.isBlank() || ownerUserId == null) return;
        String expr = "doc_id == \"" + sanitizeExpr(docId) + "\" && owner_user_id == " + ownerUserId;
        deleteInCollectionQuietly(USER_OVERLAY_TEXT_COLLECTION, expr);
        deleteInCollectionQuietly(SESSION_TEMP_COLLECTION, expr);
        deleteInCollectionQuietly(USER_DOC_MEDIA_COLLECTION, expr);
    }

    public void deleteSessionVectors(String docId, Long ownerUserId) {
        if (milvus == null || docId == null || docId.isBlank() || ownerUserId == null) return;
        String expr = "doc_id == \"" + sanitizeExpr(docId) + "\" && owner_user_id == " + ownerUserId;
        deleteInCollectionQuietly(SESSION_TEMP_COLLECTION, expr);
    }

    private void deleteInCollectionQuietly(String collection, String expr) {
        try {
            R<Boolean> has = milvus.hasCollection(HasCollectionParam.newBuilder().withCollectionName(collection).build());
            if (has == null || !Boolean.TRUE.equals(has.getData())) return;
            milvus.delete(DeleteParam.newBuilder().withCollectionName(collection).withExpr(expr).build());
        } catch (Exception ex) {
            log.warn("Milvus delete on {} ({}) failed: {}", collection, expr, ex.getMessage());
        }
    }

    // ==================== Relational Metadata & Media Alignment Lookups ====================

    public Map<String, List<UserMediaHit>> loadLinkedMediaForChunks(Long ownerUserId, List<String> chunkIds) {
        if (dataSource == null || ownerUserId == null || chunkIds == null || chunkIds.isEmpty()) return Map.of();
        schema.ensureSchema();
        String placeholders = String.join(",", Collections.nCopies(chunkIds.size(), "?"));
        String sql = "SELECT l.chunk_id, m.media_id, m.doc_id, d.file_name, m.scope, m.session_id, m.media_type, "
                + "m.crop_scope, m.page_num, m.bbox_json, m.caption_text, m.detailed_description, "
                + "m.structured_data_json, m.cos_key, m.width, m.height "
                + "FROM doc_chunk_media_links l "
                + "JOIN doc_media_units m ON l.media_id = m.media_id "
                + "JOIN user_documents d ON m.doc_id = d.doc_id "
                + "WHERE l.owner_user_id = ? AND d.status NOT IN ('DELETING','DELETED') "
                + "AND l.chunk_id IN (" + placeholders + ")";
        Map<String, List<UserMediaHit>> map = new LinkedHashMap<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, ownerUserId);
            for (int i = 0; i < chunkIds.size(); i++) ps.setString(i + 2, chunkIds.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String cid = rs.getString("chunk_id");
                    map.computeIfAbsent(cid, k -> new ArrayList<>()).add(readMediaRow(rs));
                }
            }
        } catch (Exception ex) {
            log.debug("loadLinkedMediaForChunks failed: {}", ex.getMessage());
        }
        return map;
    }

    public List<UserChunkHit> loadLinkedChunksForMedia(Long ownerUserId, String mediaId) {
        if (dataSource == null || ownerUserId == null || mediaId == null || mediaId.isBlank()) return List.of();
        schema.ensureSchema();
        String sql = "SELECT c.chunk_id, c.doc_id, d.file_name, c.owner_user_id, c.scope, c.session_id, "
                + "c.crop_scope, c.unit_type, c.media_id, c.chunk_index, c.page_num, c.content "
                + "FROM doc_chunk_media_links l "
                + "JOIN user_doc_chunks c ON l.chunk_id = c.chunk_id "
                + "JOIN user_documents d ON c.doc_id = d.doc_id "
                + "WHERE l.owner_user_id = ? AND l.media_id = ? AND d.status NOT IN ('DELETING','DELETED') "
                + "ORDER BY c.page_num ASC, c.chunk_index ASC LIMIT 6";
        List<UserChunkHit> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, ownerUserId);
            ps.setString(2, mediaId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(readChunkRow(rs));
            }
        } catch (Exception ex) {
            log.debug("loadLinkedChunksForMedia failed: {}", ex.getMessage());
        }
        return out;
    }

    public Map<String, UserMediaHit> loadMediaMapByIds(Long ownerUserId, List<String> mediaIds) {
        if (dataSource == null || ownerUserId == null || mediaIds == null || mediaIds.isEmpty()) return Map.of();
        schema.ensureSchema();
        String placeholders = String.join(",", Collections.nCopies(mediaIds.size(), "?"));
        String sql = "SELECT m.media_id, m.doc_id, d.file_name, m.scope, m.session_id, m.media_type, "
                + "m.crop_scope, m.page_num, m.bbox_json, m.caption_text, m.detailed_description, "
                + "m.structured_data_json, m.cos_key, m.width, m.height "
                + "FROM doc_media_units m JOIN user_documents d ON m.doc_id = d.doc_id "
                + "WHERE m.owner_user_id = ? AND d.status NOT IN ('DELETING','DELETED') "
                + "AND m.media_id IN (" + placeholders + ")";
        Map<String, UserMediaHit> map = new LinkedHashMap<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, ownerUserId);
            for (int i = 0; i < mediaIds.size(); i++) ps.setString(i + 2, mediaIds.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UserMediaHit hit = readMediaRow(rs);
                    map.put(hit.mediaId, hit);
                }
            }
        } catch (Exception ex) {
            log.debug("loadMediaMapByIds failed: {}", ex.getMessage());
        }
        return map;
    }

    public List<UserMediaHit> listMediaByDoc(Long ownerUserId, String docId) {
        if (dataSource == null || ownerUserId == null || docId == null || docId.isBlank()) return List.of();
        schema.ensureSchema();
        String sql = "SELECT m.media_id, m.doc_id, d.file_name, m.scope, m.session_id, m.media_type, "
                + "m.crop_scope, m.page_num, m.bbox_json, m.caption_text, m.detailed_description, "
                + "m.structured_data_json, m.cos_key, m.width, m.height "
                + "FROM doc_media_units m JOIN user_documents d ON m.doc_id = d.doc_id "
                + "WHERE m.owner_user_id = ? AND m.doc_id = ? AND d.status NOT IN ('DELETING','DELETED') "
                + "ORDER BY m.page_num ASC, m.created_at ASC";
        List<UserMediaHit> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, ownerUserId);
            ps.setString(2, docId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(readMediaRow(rs));
            }
        } catch (Exception ex) {
            log.debug("listMediaByDoc failed: {}", ex.getMessage());
        }
        return out;
    }

    public List<UserMediaHit> listSessionMedia(Long ownerUserId, String sessionId) {
        if (dataSource == null || ownerUserId == null || sessionId == null || sessionId.isBlank()) return List.of();
        schema.ensureSchema();
        String sql = "SELECT m.media_id, m.doc_id, d.file_name, m.scope, m.session_id, m.media_type, "
                + "m.crop_scope, m.page_num, m.bbox_json, m.caption_text, m.detailed_description, "
                + "m.structured_data_json, m.cos_key, m.width, m.height "
                + "FROM doc_media_units m JOIN user_documents d ON m.doc_id = d.doc_id "
                + "WHERE m.owner_user_id = ? AND m.scope = 'SESSION_ONLY' AND m.session_id = ? "
                + "AND d.status NOT IN ('DELETING','DELETED') ORDER BY m.created_at DESC LIMIT 20";
        List<UserMediaHit> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, ownerUserId);
            ps.setString(2, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(readMediaRow(rs));
            }
        } catch (Exception ex) {
            log.debug("listSessionMedia failed: {}", ex.getMessage());
        }
        return out;
    }

    private List<UserChunkHit> loadChunksByIds(Long ownerUserId, List<String> chunkIds) {
        if (dataSource == null || ownerUserId == null || chunkIds == null || chunkIds.isEmpty()) return List.of();
        schema.ensureSchema();
        String placeholders = String.join(",", Collections.nCopies(chunkIds.size(), "?"));
        String sql = "SELECT c.chunk_id, c.doc_id, d.file_name, c.owner_user_id, c.scope, c.session_id, "
                + "c.crop_scope, c.unit_type, c.media_id, c.chunk_index, c.page_num, c.content "
                + "FROM user_doc_chunks c JOIN user_documents d ON c.doc_id = d.doc_id "
                + "WHERE c.owner_user_id = ? AND d.status NOT IN ('DELETING','DELETED') "
                + "AND c.chunk_id IN (" + placeholders + ")";
        List<UserChunkHit> out = new ArrayList<>();
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, ownerUserId);
            for (int i = 0; i < chunkIds.size(); i++) ps.setString(i + 2, chunkIds.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(readChunkRow(rs));
            }
        } catch (Exception ex) {
            log.debug("loadChunksByIds failed: {}", ex.getMessage());
        }
        return out;
    }

    private List<UserChunkHit> searchMysqlBm25(Long ownerUserId, String scope, String sessionId,
                                               String cropScope, String query, int limit) {
        if (dataSource == null) return List.of();
        schema.ensureSchema();
        CrossLingualAgronomyQueryExpander.ExpandedQuery expanded = CrossLingualAgronomyQueryExpander.expand(query);
        List<String> queryTokens = extractLexicalTokens(expanded.expandedText());
        List<String> addedEnTerms = expanded.addedTerms();
        Integer pageHint = expanded.pageHint();

        Map<String, UserChunkHit> all = new LinkedHashMap<>();
        // Pass 1: SQL keyword candidate pre-fetch across ALL documents (CN + expanded EN terms + explicit page hint)
        // so one large doc or cross-lingual query never misses deep pages of 80+ page English PDFs!
        if (!queryTokens.isEmpty() || pageHint != null) {
            LinkedHashSet<String> likeSet = new LinkedHashSet<>();
            // Prioritize expanded English terms & specific alphanumeric tokens alongside Chinese terms
            for (String en : addedEnTerms) {
                if (en.length() >= 3) likeSet.add(en);
                if (likeSet.size() >= 12) break;
            }
            for (String tok : queryTokens) {
                if (tok.length() >= 2) likeSet.add(tok);
                if (likeSet.size() >= 20) break;
            }
            List<String> likeTokens = new ArrayList<>(likeSet);
            if (!likeTokens.isEmpty() || pageHint != null) {
                StringBuilder kwSql = new StringBuilder(
                        "SELECT c.chunk_id, c.doc_id, d.file_name, c.owner_user_id, c.scope, c.session_id, "
                                + "c.crop_scope, c.unit_type, c.media_id, c.chunk_index, c.page_num, c.content "
                                + "FROM user_doc_chunks c JOIN user_documents d ON c.doc_id = d.doc_id "
                                + "WHERE c.owner_user_id = ? AND c.scope = ? AND d.status NOT IN ('DELETING','DELETED') ");
                List<Object> kwParams = new ArrayList<>();
                kwParams.add(ownerUserId);
                kwParams.add(scope);
                if ("SESSION_ONLY".equals(scope)) {
                    kwSql.append("AND c.session_id = ? ");
                    kwParams.add(sessionId);
                } else if (cropScope != null && !cropScope.isBlank() && !"all".equalsIgnoreCase(cropScope)) {
                    kwSql.append("AND (c.crop_scope = ? OR c.crop_scope = 'general_agri') ");
                    kwParams.add(cropScope);
                }
                kwSql.append("AND (");
                int condIdx = 0;
                if (pageHint != null) {
                    kwSql.append("c.page_num = ?");
                    kwParams.add(pageHint);
                    condIdx++;
                }
                for (String lt : likeTokens) {
                    if (condIdx > 0) kwSql.append(" OR ");
                    kwSql.append("LOWER(c.content) LIKE ? OR LOWER(d.file_name) LIKE ?");
                    String pattern = "%" + lt.toLowerCase(java.util.Locale.ROOT) + "%";
                    kwParams.add(pattern);
                    kwParams.add(pattern);
                    condIdx++;
                }
                kwSql.append(") ORDER BY CASE WHEN c.unit_type IN ('TABLE','TEXT') THEN 0 ELSE 1 END, c.created_at DESC LIMIT 360");
                loadChunkCandidates(kwSql.toString(), kwParams, all);
            }
        }

        // Pass 2: Recent chunks fallback (capped per-query) so broad/blank queries still have candidates
        if (all.size() < 200) {
            StringBuilder sql = new StringBuilder(
                    "SELECT c.chunk_id, c.doc_id, d.file_name, c.owner_user_id, c.scope, c.session_id, "
                            + "c.crop_scope, c.unit_type, c.media_id, c.chunk_index, c.page_num, c.content "
                            + "FROM user_doc_chunks c JOIN user_documents d ON c.doc_id = d.doc_id "
                            + "WHERE c.owner_user_id = ? AND c.scope = ? AND d.status NOT IN ('DELETING','DELETED') ");
            List<Object> params = new ArrayList<>();
            params.add(ownerUserId);
            params.add(scope);
            if ("SESSION_ONLY".equals(scope)) {
                sql.append("AND c.session_id = ? ");
                params.add(sessionId);
            } else if (cropScope != null && !cropScope.isBlank() && !"all".equalsIgnoreCase(cropScope)) {
                sql.append("AND (c.crop_scope = ? OR c.crop_scope = 'general_agri') ");
                params.add(cropScope);
            }
            sql.append("ORDER BY c.created_at DESC LIMIT 250");
            loadChunkCandidates(sql.toString(), params, all);
        }

        if (all.isEmpty()) return List.of();

        // If query is blank (e.g., "summarize the uploaded document"), return initial ordered chunks
        if (query == null || query.isBlank()) {
            List<UserChunkHit> ordered = new ArrayList<>(all.values());
            ordered.sort(Comparator.comparingInt((UserChunkHit h) -> h.pageNum).thenComparingInt(h -> h.chunkIndex));
            return ordered.size() > limit ? new ArrayList<>(ordered.subList(0, limit)) : ordered;
        }

        List<KnowledgeBm25.Document> docs = new ArrayList<>(all.size());
        for (UserChunkHit hit : all.values()) {
            docs.add(new KnowledgeBm25.Document(hit.chunkId, hit.docTitle + " " + hit.content));
        }
        KnowledgeBm25.Bm25Corpus corpus = new KnowledgeBm25().buildCorpus(docs);
        Map<String, Double> bm25Map = new LinkedHashMap<>();
        double maxBm25 = 0.0;
        String bm25Query = expanded.expandedText();
        for (KnowledgeBm25.ScoredDocument sd : corpus.scoreAgainst(bm25Query, Math.max(limit * 4, 32))) {
            if (sd.score() > 0) {
                bm25Map.put(sd.document().id(), sd.score());
                if (sd.score() > maxBm25) maxBm25 = sd.score();
            }
        }

        // Hybrid lexical calibration: normalize BM25 + bilingual anchor coverage + explicit page hint boost
        List<UserChunkHit> scoredOut = new ArrayList<>();
        for (UserChunkHit hit : all.values()) {
            String hayLower = ((hit.docTitle == null ? "" : hit.docTitle) + " " + (hit.content == null ? "" : hit.content))
                    .toLowerCase(java.util.Locale.ROOT);
            double normBm25 = maxBm25 > 0 ? (bm25Map.getOrDefault(hit.chunkId, 0.0) / maxBm25) : 0.0;
            double tokenCoverage = computeAnchorOverlap(hayLower, queryTokens);
            double enCoverage = addedEnTerms.isEmpty() ? 0.0 : computeAnchorOverlap(hayLower, addedEnTerms);
            double effectiveCoverage = Math.max(tokenCoverage, enCoverage * 0.92);
            boolean pageMatch = pageHint != null && hit.pageNum == pageHint;
            if (normBm25 <= 0 && effectiveCoverage <= 0 && !pageMatch) continue;

            double calibrated = Math.min(0.95, normBm25 * 0.55 + effectiveCoverage * 0.55);
            if (pageMatch) {
                calibrated = Math.min(0.96, calibrated + 0.16);
            }
            if ("TABLE".equals(hit.unitType) && (hayLower.contains("|") && (query.contains("表") || query.contains("配比") || query.contains("PHI") || query.contains("REI")))) {
                calibrated = Math.min(0.96, calibrated + 0.10);
            }
            if ("MEDIA_DESC".equals(hit.unitType) && (query.contains("图") || query.contains("折线") || query.contains("柱状"))) {
                calibrated = Math.min(0.96, calibrated + 0.08);
            }
            if (calibrated >= lexicalDegradedMinScore) {
                hit.bm25Score = calibrated;
                scoredOut.add(hit);
            }
        }
        scoredOut.sort(Comparator.comparingDouble((UserChunkHit h) -> h.bm25Score).reversed());
        if (scoredOut.size() > limit) {
            scoredOut = new ArrayList<>(scoredOut.subList(0, limit));
        }

        // For SESSION_ONLY, if user asked a generic question ("这份文档讲了什么"), return leading chunks
        if (scoredOut.isEmpty() && "SESSION_ONLY".equals(scope)) {
            List<UserChunkHit> ordered = new ArrayList<>(all.values());
            ordered.sort(Comparator.comparingInt((UserChunkHit h) -> h.pageNum).thenComparingInt(h -> h.chunkIndex));
            for (UserChunkHit h : ordered) h.bm25Score = 0.25;
            return ordered.size() > limit ? new ArrayList<>(ordered.subList(0, limit)) : ordered;
        }
        return scoredOut;
    }

    private void loadChunkCandidates(String sql, List<Object> params, Map<String, UserChunkHit> target) {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.size(); i++) {
                Object v = params.get(i);
                if (v instanceof Long l) ps.setLong(i + 1, l);
                else if (v instanceof Integer n) ps.setInt(i + 1, n);
                else ps.setString(i + 1, String.valueOf(v));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UserChunkHit hit = readChunkRow(rs);
                    target.putIfAbsent(hit.chunkId, hit);
                }
            }
        } catch (Exception ex) {
            log.debug("loadChunkCandidates failed: {}", ex.getMessage());
        }
    }

    private List<String> extractLexicalTokens(String query) {
        if (query == null || query.isBlank()) return List.of();
        LinkedHashSet<String> tokens = new LinkedHashSet<>();
        // 1. Whitespace/punctuation split terms (preserves codes like MM_QA_DOCX_REDLINE_2026, 1500倍液, 18.6%, 128mm, PHI, 表1)
        for (String raw : query.split("[\\s,，。；;、？?!！()（）\\[\\]《》\"'：:]+")) {
            String t = raw.trim();
            if (t.length() >= 2) tokens.add(t);
        }
        // 2. Also extract distinct alphanumeric/unit anchors and CJK 2-4 char sub-phrases
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[A-Za-z0-9_\\-.%]+(?:[\\u4e00-\\u9fa5]{1,3})?|[\\u4e00-\\u9fa5]{2,8}")
                .matcher(query);
        while (m.find()) {
            String tok = m.group().trim();
            if (tok.length() >= 2) tokens.add(tok);
            // If long CJK span (>4 chars), add leading/trailing 2-3 char anchors
            if (tok.matches("[\\u4e00-\\u9fa5]{5,}")) {
                tokens.add(tok.substring(0, 3));
                tokens.add(tok.substring(tok.length() - 3));
            }
        }
        return new ArrayList<>(tokens);
    }

    private double computeAnchorOverlap(String hayLower, List<String> tokens) {
        if (tokens == null || tokens.isEmpty() || hayLower == null || hayLower.isBlank()) return 0.0;
        double weightedHits = 0.0;
        double totalWeight = 0.0;
        for (String tok : tokens) {
            String lower = tok.toLowerCase(java.util.Locale.ROOT);
            // Give stronger weight to specific identifiers, dosage numbers, and domain nouns
            boolean specific = lower.matches(".*[0-9_].*") || lower.length() >= 3;
            double w = specific ? 1.5 : 1.0;
            totalWeight += w;
            if (hayLower.contains(lower)) {
                weightedHits += w;
            }
        }
        return totalWeight <= 0 ? 0.0 : (weightedHits / totalWeight);
    }

    private List<UserChunkHit> fuseChunkHits(List<UserChunkHit> dense, List<UserChunkHit> lexical, int limit) {
        Map<String, UserChunkHit> merged = new LinkedHashMap<>();
        List<UserChunkHit> denseSorted = dense == null ? new ArrayList<>() : new ArrayList<>(dense);
        denseSorted.sort(Comparator.comparingDouble((UserChunkHit h) -> h.vectorScore).reversed());
        int rank = 0;
        for (UserChunkHit h : denseSorted) {
            h.rrfScore += 1.0 / (60.0 + (++rank));
            merged.put(h.chunkId, h);
        }
        List<UserChunkHit> lexicalSorted = lexical == null ? new ArrayList<>() : new ArrayList<>(lexical);
        lexicalSorted.sort(Comparator.comparingDouble((UserChunkHit h) -> h.bm25Score).reversed());
        rank = 0;
        for (UserChunkHit h : lexicalSorted) {
            UserChunkHit existing = merged.get(h.chunkId);
            if (existing == null) {
                h.rrfScore = 1.0 / (60.0 + (++rank));
                merged.put(h.chunkId, h);
            } else {
                existing.bm25Score = h.bm25Score;
                existing.rrfScore += 1.0 / (60.0 + (++rank));
            }
        }
        List<UserChunkHit> list = new ArrayList<>(merged.values());
        list.sort(Comparator.comparingDouble((UserChunkHit h) -> h.rrfScore).reversed()
                .thenComparingDouble((UserChunkHit h) -> h.vectorScore).reversed());
        return list.size() > limit ? new ArrayList<>(list.subList(0, limit)) : list;
    }

    // ==================== Collection Provisioning ====================

    private boolean ensureOverlayTextCollection() {
        if (readyCollections.contains(USER_OVERLAY_TEXT_COLLECTION)) return true;
        synchronized (this) {
            if (readyCollections.contains(USER_OVERLAY_TEXT_COLLECTION)) return true;
            try {
                R<Boolean> has = milvus.hasCollection(HasCollectionParam.newBuilder().withCollectionName(USER_OVERLAY_TEXT_COLLECTION).build());
                if (has == null || has.getStatus() != R.Status.Success.getCode()) return false;
                if (!Boolean.TRUE.equals(has.getData())) {
                    R<RpcStatus> created = milvus.createCollection(CreateCollectionParam.newBuilder()
                            .withCollectionName(USER_OVERLAY_TEXT_COLLECTION)
                            .withDescription("FarMap user overlay agricultural document chunks (1024d Qwen)")
                            .addFieldType(pkVarchar("chunk_id", 160))
                            .addFieldType(vectorField("vector", TEXT_DIM))
                            .addFieldType(int64Field("owner_user_id"))
                            .addFieldType(varchar("scope", 32))
                            .addFieldType(varchar("doc_id", 96))
                            .addFieldType(varchar("crop_scope", 32))
                            .addFieldType(varchar("unit_type", 24))
                            .addFieldType(varchar("media_id", 96))
                            .addFieldType(int64Field("page_num"))
                            .addFieldType(varchar("content_hash", 64))
                            .build());
                    if (created == null || created.getStatus() != R.Status.Success.getCode()) return false;
                    createCosineIndex(USER_OVERLAY_TEXT_COLLECTION, "vector");
                }
                milvus.loadCollection(LoadCollectionParam.newBuilder().withCollectionName(USER_OVERLAY_TEXT_COLLECTION).build());
                readyCollections.add(USER_OVERLAY_TEXT_COLLECTION);
                return true;
            } catch (Exception ex) {
                log.debug("ensureOverlayTextCollection failed: {}", ex.getMessage());
                return false;
            }
        }
    }

    private boolean ensureSessionTempCollection() {
        if (readyCollections.contains(SESSION_TEMP_COLLECTION)) return true;
        synchronized (this) {
            if (readyCollections.contains(SESSION_TEMP_COLLECTION)) return true;
            try {
                R<Boolean> has = milvus.hasCollection(HasCollectionParam.newBuilder().withCollectionName(SESSION_TEMP_COLLECTION).build());
                if (has == null || has.getStatus() != R.Status.Success.getCode()) return false;
                if (!Boolean.TRUE.equals(has.getData())) {
                    R<RpcStatus> created = milvus.createCollection(CreateCollectionParam.newBuilder()
                            .withCollectionName(SESSION_TEMP_COLLECTION)
                            .withDescription("FarMap ephemeral session-only document chunks (1024d Qwen)")
                            .addFieldType(pkVarchar("chunk_id", 160))
                            .addFieldType(vectorField("vector", TEXT_DIM))
                            .addFieldType(int64Field("owner_user_id"))
                            .addFieldType(varchar("session_id", 128))
                            .addFieldType(varchar("doc_id", 96))
                            .addFieldType(varchar("unit_type", 24))
                            .addFieldType(varchar("media_id", 96))
                            .addFieldType(int64Field("page_num"))
                            .addFieldType(varchar("content_hash", 64))
                            .build());
                    if (created == null || created.getStatus() != R.Status.Success.getCode()) return false;
                    createCosineIndex(SESSION_TEMP_COLLECTION, "vector");
                }
                milvus.loadCollection(LoadCollectionParam.newBuilder().withCollectionName(SESSION_TEMP_COLLECTION).build());
                readyCollections.add(SESSION_TEMP_COLLECTION);
                return true;
            } catch (Exception ex) {
                log.debug("ensureSessionTempCollection failed: {}", ex.getMessage());
                return false;
            }
        }
    }

    private boolean ensureUserMediaCollection() {
        if (readyCollections.contains(USER_DOC_MEDIA_COLLECTION)) return true;
        synchronized (this) {
            if (readyCollections.contains(USER_DOC_MEDIA_COLLECTION)) return true;
            try {
                R<Boolean> has = milvus.hasCollection(HasCollectionParam.newBuilder().withCollectionName(USER_DOC_MEDIA_COLLECTION).build());
                if (has == null || has.getStatus() != R.Status.Success.getCode()) return false;
                if (!Boolean.TRUE.equals(has.getData())) {
                    R<RpcStatus> created = milvus.createCollection(CreateCollectionParam.newBuilder()
                            .withCollectionName(USER_DOC_MEDIA_COLLECTION)
                            .withDescription("FarMap user document extracted media figures (1152d tongyi-embedding-vision-plus)")
                            .addFieldType(pkVarchar("media_id", 96))
                            .addFieldType(vectorField("embedding", VISION_DIM))
                            .addFieldType(int64Field("owner_user_id"))
                            .addFieldType(varchar("scope", 32))
                            .addFieldType(varchar("session_id", 128))
                            .addFieldType(varchar("doc_id", 96))
                            .addFieldType(varchar("media_type", 24))
                            .addFieldType(varchar("crop_scope", 32))
                            .addFieldType(int64Field("page_num"))
                            .addFieldType(varchar("cos_key", 512))
                            .build());
                    if (created == null || created.getStatus() != R.Status.Success.getCode()) return false;
                    createCosineIndex(USER_DOC_MEDIA_COLLECTION, "embedding");
                }
                milvus.loadCollection(LoadCollectionParam.newBuilder().withCollectionName(USER_DOC_MEDIA_COLLECTION).build());
                readyCollections.add(USER_DOC_MEDIA_COLLECTION);
                return true;
            } catch (Exception ex) {
                log.debug("ensureUserMediaCollection failed: {}", ex.getMessage());
                return false;
            }
        }
    }

    private void createCosineIndex(String collection, String field) {
        milvus.createIndex(CreateIndexParam.newBuilder()
                .withCollectionName(collection)
                .withFieldName(field)
                .withIndexType(IndexType.IVF_FLAT)
                .withMetricType(MetricType.COSINE)
                .withExtraParam("{\"nlist\": 64}")
                .withSyncMode(Boolean.TRUE)
                .build());
    }

    private FieldType pkVarchar(String name, int max) {
        return FieldType.newBuilder().withName(name).withDataType(DataType.VarChar).withMaxLength(max).withPrimaryKey(true).withAutoID(false).build();
    }

    private FieldType varchar(String name, int max) {
        return FieldType.newBuilder().withName(name).withDataType(DataType.VarChar).withMaxLength(max).build();
    }

    private FieldType int64Field(String name) {
        return FieldType.newBuilder().withName(name).withDataType(DataType.Int64).build();
    }

    private FieldType vectorField(String name, int dim) {
        return FieldType.newBuilder().withName(name).withDataType(DataType.FloatVector).withDimension(dim).build();
    }

    private UserChunkHit readChunkRow(ResultSet rs) throws Exception {
        return new UserChunkHit(
                rs.getString("chunk_id"),
                rs.getString("doc_id"),
                rs.getString("file_name"),
                rs.getLong("owner_user_id"),
                rs.getString("scope"),
                rs.getString("session_id"),
                rs.getString("crop_scope"),
                rs.getString("unit_type"),
                rs.getString("media_id"),
                rs.getInt("chunk_index"),
                rs.getInt("page_num"),
                rs.getString("content")
        );
    }

    private UserMediaHit readMediaRow(ResultSet rs) throws Exception {
        String cosKey = rs.getString("cos_key");
        String signedUrl = (cosKey != null && !cosKey.isBlank() && cosStorage != null)
                ? cosStorage.generateSignedGetUrl(cosKey, Duration.ofMinutes(45))
                : null;
        return new UserMediaHit(
                rs.getString("media_id"),
                rs.getString("doc_id"),
                rs.getString("file_name"),
                rs.getString("scope"),
                rs.getString("session_id"),
                rs.getString("media_type"),
                rs.getString("crop_scope"),
                rs.getInt("page_num"),
                rs.getString("bbox_json"),
                rs.getString("caption_text"),
                rs.getString("detailed_description"),
                rs.getString("structured_data_json"),
                cosKey,
                signedUrl,
                rs.getObject("width") instanceof Number n ? n.intValue() : null,
                rs.getObject("height") instanceof Number n ? n.intValue() : null
        );
    }

    private String sanitizeExpr(String s) {
        return s == null ? "" : s.replace("\\", "").replace("\"", "");
    }

    private String safe(String s, String fallback) {
        return (s == null || s.isBlank()) ? fallback : s;
    }

    public record TextVectorRow(
            String chunkId, Long ownerUserId, String scope, String sessionId, String docId,
            String cropScope, String unitType, String mediaId, int pageNum, String contentHash, List<Float> vector
    ) {}

    public record MediaVectorRow(
            String mediaId, Long ownerUserId, String scope, String sessionId, String docId,
            String mediaType, String cropScope, int pageNum, String cosKey, List<Float> embedding
    ) {}

    public static final class UserChunkHit {
        public final String chunkId, docId, docTitle, scope, sessionId, cropScope, unitType, mediaId, content;
        public final long ownerUserId;
        public final int chunkIndex, pageNum;
        public double vectorScore;
        public double bm25Score;
        public double rrfScore;

        public UserChunkHit(String chunkId, String docId, String docTitle, long ownerUserId, String scope,
                            String sessionId, String cropScope, String unitType, String mediaId,
                            int chunkIndex, int pageNum, String content) {
            this.chunkId = chunkId; this.docId = docId; this.docTitle = docTitle; this.ownerUserId = ownerUserId;
            this.scope = scope; this.sessionId = sessionId; this.cropScope = cropScope; this.unitType = unitType;
            this.mediaId = mediaId; this.chunkIndex = chunkIndex; this.pageNum = pageNum; this.content = content;
        }
    }

    public static final class UserMediaHit {
        public final String mediaId, docId, docTitle, scope, sessionId, mediaType, cropScope;
        public final int pageNum;
        public final String bboxJson, captionText, detailedDescription, structuredDataJson, cosKey, imageUrl;
        public final Integer width, height;
        public double score;

        public UserMediaHit(String mediaId, String docId, String docTitle, String scope, String sessionId,
                            String mediaType, String cropScope, int pageNum, String bboxJson, String captionText,
                            String detailedDescription, String structuredDataJson, String cosKey, String imageUrl,
                            Integer width, Integer height) {
            this.mediaId = mediaId; this.docId = docId; this.docTitle = docTitle; this.scope = scope;
            this.sessionId = sessionId; this.mediaType = mediaType; this.cropScope = cropScope;
            this.pageNum = pageNum; this.bboxJson = bboxJson; this.captionText = captionText;
            this.detailedDescription = detailedDescription; this.structuredDataJson = structuredDataJson;
            this.cosKey = cosKey; this.imageUrl = imageUrl; this.width = width; this.height = height;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("mediaId", mediaId);
            m.put("docId", docId);
            m.put("docTitle", docTitle);
            m.put("imageOrigin", "USER_DOC_MEDIA");
            m.put("scope", scope);
            m.put("mediaType", mediaType);
            m.put("cropScope", cropScope);
            m.put("pageNum", pageNum);
            m.put("bboxJson", bboxJson);
            m.put("labelCn", (captionText != null && !captionText.isBlank()) ? captionText : ("第 " + pageNum + " 页" + mediaType));
            m.put("sourceLabel", "我的文档 · 《" + docTitle + "》第 " + pageNum + " 页");
            m.put("captionText", captionText);
            m.put("detailedDescription", detailedDescription);
            m.put("structuredDataJson", structuredDataJson);
            m.put("imageUrl", imageUrl);
            m.put("score", score > 0 ? score : null);
            if (width != null) m.put("width", width);
            if (height != null) m.put("height", height);
            return m;
        }
    }
}
