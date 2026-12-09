package com.mei.zhgy.service.docupload;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mei.zhgy.service.knowledge.AgronomyOntologyGraphService;
import com.mei.zhgy.service.storage.TencentCosStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Per-User Overlay Knowledge Graph Engine (OverlayFS model):
 * - System base rows (scope='SYSTEM', owner_user_id=0) are STRICTLY READ-ONLY and never mutated or deleted.
 * - 3-stage entity disambiguation:
 *   Stage 1: Match 36 canonical SYSTEM ontology terms -> reuses SYSTEM entity_id; writes ONLY
 *            USER_OVERLAY attribution rows, incremental edges, and entity-media links.
 *   Stage 2: Match user's existing USER_OVERLAY entities -> reuses existing entity_id.
 *   Stage 3: Create novel USER_OVERLAY entities (custom fertilizers, local cultivars, treatments).
 * - Authoritative cascading deletion via kg_entity_chunk_attr / kg_edge_chunk_attr / kg_entity_media_links,
 *   strictly bounded by WHERE scope='USER_OVERLAY' AND owner_user_id=?.
 */
@Service
public class UserOverlayKnowledgeGraphService {
    private static final Logger log = LoggerFactory.getLogger(UserOverlayKnowledgeGraphService.class);
    public static final String SCOPE_SYSTEM = "SYSTEM";
    public static final String SCOPE_USER_OVERLAY = "USER_OVERLAY";

    private static final Pattern CUSTOM_INPUT_PATTERN = Pattern.compile(
            "([\\u4e00-\\u9fa5A-Za-z0-9]{2,14}(?:叶面肥|水溶肥|复合肥|生物菌肥|有机肥|杀菌剂|杀虫剂|杀螨剂|调节剂|诱捕器|营养液|微肥))"
    );

    private final DataSource dataSource;
    private final UserDocumentSchemaInitializer schema;
    private final TencentCosStorageService cosStorage;
    private final ObjectMapper mapper = new ObjectMapper();

    @Autowired
    public UserOverlayKnowledgeGraphService(
            @Autowired(required = false) DataSource dataSource,
            UserDocumentSchemaInitializer schema,
            @Autowired(required = false) TencentCosStorageService cosStorage) {
        this.dataSource = dataSource;
        this.schema = schema;
        this.cosStorage = cosStorage;
    }

    /**
     * Incrementally indexes an agricultural document (USER_OVERLAY) into the user's overlay KG.
     * NEVER mutates any scope='SYSTEM' row.
     */
    public OverlayIndexSummary indexDocumentToOverlayKg(
            String docId,
            Long ownerUserId,
            String docTitle,
            List<ChunkInput> chunks,
            List<MediaInput> mediaUnits,
            List<DocumentVisionAnalyzer.ExtractedEntity> vlmEntities,
            List<DocumentVisionAnalyzer.ExtractedRelation> vlmRelations) {
        if (dataSource == null || ownerUserId == null || ownerUserId <= 0 || docId == null || docId.isBlank()) {
            return new OverlayIndexSummary(0, 0, 0);
        }
        schema.ensureSchema();
        List<AgronomyOntologyGraphService.CanonicalTerm> systemTerms = AgronomyOntologyGraphService.canonicalTerms();
        Set<String> systemEntityIds = new LinkedHashSet<>();
        for (var t : systemTerms) systemEntityIds.add(t.id());

        int attrWrites = 0;
        int edgeWrites = 0;
        int mediaLinks = 0;
        Instant now = Instant.now();

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                // Guard: abort immediately if document entered DELETING state concurrently
                if (isDocDeleting(conn, docId, ownerUserId)) {
                    conn.rollback();
                    return new OverlayIndexSummary(0, 0, 0);
                }

                // Load existing user overlay entities for Stage-2 disambiguation
                Map<String, OverlayEntityRef> existingUserEntities = loadUserOverlayEntities(conn, ownerUserId);
                Map<String, ResolvedEntity> resolvedByName = new LinkedHashMap<>();
                Set<String> touchedUserEntityIds = new LinkedHashSet<>();
                Set<String> touchedEdgeIds = new LinkedHashSet<>();

                // Register VLM-extracted entities via 3-stage disambiguation
                if (vlmEntities != null) {
                    for (var ve : vlmEntities) {
                        ResolvedEntity re = resolveEntity3Stage(ve.name(), ve.category(), systemTerms, existingUserEntities, ownerUserId);
                        if (re != null) {
                            resolvedByName.put(normName(ve.name()), re);
                            if (!re.isSystem()) {
                                upsertUserOverlayEntityRow(conn, ownerUserId, re, docTitle, "", now);
                                existingUserEntities.put(normName(re.canonicalName()), new OverlayEntityRef(re.entityId(), re.canonicalName(), re.category(), re.aliases()));
                                touchedUserEntityIds.add(re.entityId());
                            }
                        }
                    }
                }

                // Scan chunks for Stage-1 system terms + novel custom agronomy inputs + co-occurrence edges
                if (chunks != null) {
                    for (ChunkInput chunk : chunks) {
                        String hay = (docTitle == null ? "" : docTitle) + " " + (chunk.content() == null ? "" : chunk.content());
                        List<ResolvedEntity> matchedInChunk = new ArrayList<>();
                        Set<String> matchedIdsInChunk = new LinkedHashSet<>();

                        // Stage 1: match canonical SYSTEM ontology terms (never modify SYSTEM row!)
                        for (var term : systemTerms) {
                            if (matchesAny(hay, term.aliases())) {
                                ResolvedEntity re = new ResolvedEntity(term.id(), term.label(), term.category(), true, term.aliases());
                                if (matchedIdsInChunk.add(re.entityId())) {
                                    matchedInChunk.add(re);
                                    resolvedByName.putIfAbsent(normName(re.canonicalName()), re);
                                }
                            }
                        }

                        // Stage 2: match existing user USER_OVERLAY entities directly against chunk text
                        for (OverlayEntityRef existing : existingUserEntities.values()) {
                            if (existing.canonicalName() != null && !existing.canonicalName().isBlank()
                                    && hay.contains(existing.canonicalName())
                                    && matchedIdsInChunk.add(existing.entityId())) {
                                ResolvedEntity re = new ResolvedEntity(existing.entityId(), existing.canonicalName(), existing.category(), false, existing.aliases());
                                matchedInChunk.add(re);
                                resolvedByName.putIfAbsent(normName(re.canonicalName()), re);
                            }
                        }

                        // Stage 2b & 3: match VLM entities or extract novel custom agricultural inputs mentioned in chunk
                        for (ResolvedEntity known : resolvedByName.values()) {
                            if (!known.isSystem() && hay.contains(known.canonicalName()) && matchedIdsInChunk.add(known.entityId())) {
                                matchedInChunk.add(known);
                            }
                        }
                        Matcher m = CUSTOM_INPUT_PATTERN.matcher(chunk.content() == null ? "" : chunk.content());
                        int customCap = 0;
                        while (m.find() && customCap < 3) {
                            String candidate = m.group(1).trim();
                            if (candidate.length() < 3 || candidate.length() > 16) continue;
                            // Skip regex superstring if an existing USER_OVERLAY entity already matched inside it
                            boolean subsumedByMatched = matchedInChunk.stream()
                                    .anyMatch(e -> !e.isSystem() && candidate.contains(e.canonicalName()));
                            if (subsumedByMatched) continue;
                            ResolvedEntity re = resolveEntity3Stage(candidate, "source", systemTerms, existingUserEntities, ownerUserId);
                            if (re != null && matchedIdsInChunk.add(re.entityId())) {
                                matchedInChunk.add(re);
                                resolvedByName.putIfAbsent(normName(candidate), re);
                                if (!re.isSystem()) {
                                    upsertUserOverlayEntityRow(conn, ownerUserId, re, docTitle, excerptFor(chunk.content(), candidate), now);
                                    existingUserEntities.put(normName(re.canonicalName()), new OverlayEntityRef(re.entityId(), re.canonicalName(), re.category(), re.aliases()));
                                    touchedUserEntityIds.add(re.entityId());
                                }
                                customCap++;
                            }
                        }

                        // Persist authoritative entity-chunk attributions (USER_OVERLAY)
                        for (ResolvedEntity re : matchedInChunk) {
                            String excerpt = excerptFor(chunk.content(), re.canonicalName());
                            insertEntityChunkAttr(conn, ownerUserId, re.entityId(), docId, chunk.chunkId(), docTitle, excerpt, now);
                            attrWrites++;
                            if (!re.isSystem()) touchedUserEntityIds.add(re.entityId());
                        }

                        // Persist incremental directed edges in USER_OVERLAY
                        for (ResolvedEntity a : matchedInChunk) {
                            for (ResolvedEntity b : matchedInChunk) {
                                if (a.entityId().equals(b.entityId())) continue;
                                String rel = relationBetween(a.category(), b.category());
                                if (rel == null) continue;
                                String edgeId = overlayEdgeId(ownerUserId, a.entityId(), b.entityId(), rel);
                                upsertUserOverlayEdge(conn, ownerUserId, edgeId, a.entityId(), b.entityId(), rel, now);
                                insertEdgeChunkAttr(conn, ownerUserId, edgeId, docId, chunk.chunkId(), now);
                                touchedEdgeIds.add(edgeId);
                                edgeWrites++;
                            }
                        }
                    }
                }

                // Persist explicit VLM-extracted semantic relations
                if (vlmRelations != null && !vlmRelations.isEmpty()) {
                    String anchorChunkId = (chunks != null && !chunks.isEmpty()) ? chunks.get(0).chunkId() : ("doc-meta-" + docId);
                    for (var rel : vlmRelations) {
                        ResolvedEntity src = resolveEntity3Stage(rel.source(), "source", systemTerms, existingUserEntities, ownerUserId);
                        ResolvedEntity tgt = resolveEntity3Stage(rel.target(), "source", systemTerms, existingUserEntities, ownerUserId);
                        if (src == null || tgt == null || src.entityId().equals(tgt.entityId())) continue;
                        if (!src.isSystem()) {
                            upsertUserOverlayEntityRow(conn, ownerUserId, src, docTitle, rel.source() + " " + rel.relation() + " " + rel.target(), now);
                            existingUserEntities.put(normName(src.canonicalName()), new OverlayEntityRef(src.entityId(), src.canonicalName(), src.category(), src.aliases()));
                            touchedUserEntityIds.add(src.entityId());
                        }
                        if (!tgt.isSystem()) {
                            upsertUserOverlayEntityRow(conn, ownerUserId, tgt, docTitle, rel.source() + " " + rel.relation() + " " + rel.target(), now);
                            existingUserEntities.put(normName(tgt.canonicalName()), new OverlayEntityRef(tgt.entityId(), tgt.canonicalName(), tgt.category(), tgt.aliases()));
                            touchedUserEntityIds.add(tgt.entityId());
                        }
                        String label = rel.relation().length() > 32 ? rel.relation().substring(0, 32) : rel.relation();
                        String edgeId = overlayEdgeId(ownerUserId, src.entityId(), tgt.entityId(), label);
                        upsertUserOverlayEdge(conn, ownerUserId, edgeId, src.entityId(), tgt.entityId(), label, now);
                        insertEdgeChunkAttr(conn, ownerUserId, edgeId, docId, anchorChunkId, now);
                        touchedEdgeIds.add(edgeId);
                        edgeWrites++;
                    }
                }

                // Link extracted document figures/charts to matched entities via kg_entity_media_links
                if (mediaUnits != null) {
                    for (MediaInput media : mediaUnits) {
                        String hay = (media.caption() == null ? "" : media.caption()) + " " + (media.description() == null ? "" : media.description());
                        Set<String> linked = new LinkedHashSet<>();
                        for (var term : systemTerms) {
                            if (matchesAny(hay, term.aliases())) linked.add(term.id());
                        }
                        for (ResolvedEntity re : resolvedByName.values()) {
                            if (hay.contains(re.canonicalName())) linked.add(re.entityId());
                        }
                        for (String entityId : linked) {
                            insertEntityMediaLink(conn, ownerUserId, entityId, docId, media.mediaId(),
                                    media.caption() == null ? media.mediaType() : truncate(media.caption(), 200), now);
                            mediaLinks++;
                        }
                    }
                }

                // Recompute accurate counts/summaries for touched USER_OVERLAY entities & edges
                recomputeUserOverlayEntities(conn, ownerUserId, touchedUserEntityIds, now);
                recomputeUserOverlayEdges(conn, ownerUserId, touchedEdgeIds, now);

                // Final race check before commit
                if (isDocDeleting(conn, docId, ownerUserId)) {
                    conn.rollback();
                    return new OverlayIndexSummary(0, 0, 0);
                }
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        } catch (Exception ex) {
            log.warn("indexDocumentToOverlayKg failed for docId={}: {}", docId, ex.getMessage());
        }
        return new OverlayIndexSummary(attrWrites, edgeWrites, mediaLinks);
    }

    /**
     * Authoritative cascading removal of a document from a user's Overlay KG.
     * Enforces strict WHERE scope = 'USER_OVERLAY' AND owner_user_id = ? on every statement.
     * System base KG rows (scope='SYSTEM', owner_user_id=0) are NEVER touched.
     */
    public OverlayDeleteSummary removeDocumentFromOverlayKg(String docId, Long ownerUserId) {
        if (dataSource == null || ownerUserId == null || ownerUserId <= 0 || docId == null || docId.isBlank()) {
            return new OverlayDeleteSummary(0, 0, 0);
        }
        schema.ensureSchema();
        int removedEntities = 0;
        int removedEdges = 0;
        int removedMediaLinks = 0;
        Instant now = Instant.now();

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                Set<String> affectedEntities = new LinkedHashSet<>();
                Set<String> affectedEdges = new LinkedHashSet<>();

                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT DISTINCT entity_id FROM kg_entity_chunk_attr WHERE doc_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'")) {
                    ps.setString(1, docId);
                    ps.setLong(2, ownerUserId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) affectedEntities.add(rs.getString(1));
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT DISTINCT entity_id FROM kg_entity_media_links WHERE doc_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'")) {
                    ps.setString(1, docId);
                    ps.setLong(2, ownerUserId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) affectedEntities.add(rs.getString(1));
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT DISTINCT edge_id FROM kg_edge_chunk_attr WHERE doc_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'")) {
                    ps.setString(1, docId);
                    ps.setLong(2, ownerUserId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) affectedEdges.add(rs.getString(1));
                    }
                }

                // 1. Delete attribution & media link rows strictly scoped to this doc + user + USER_OVERLAY
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM kg_entity_chunk_attr WHERE doc_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'")) {
                    ps.setString(1, docId);
                    ps.setLong(2, ownerUserId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM kg_edge_chunk_attr WHERE doc_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'")) {
                    ps.setString(1, docId);
                    ps.setLong(2, ownerUserId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "DELETE FROM kg_entity_media_links WHERE doc_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'")) {
                    ps.setString(1, docId);
                    ps.setLong(2, ownerUserId);
                    removedMediaLinks = ps.executeUpdate();
                }

                // 2. Prune orphaned USER_OVERLAY edges or recompute remaining weights
                for (String edgeId : affectedEdges) {
                    int remaining = scalarInt(conn,
                            "SELECT COUNT(*) FROM kg_edge_chunk_attr WHERE edge_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'",
                            edgeId, ownerUserId);
                    if (remaining <= 0) {
                        try (PreparedStatement ps = conn.prepareStatement(
                                "DELETE FROM kg_edges WHERE edge_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'")) {
                            ps.setString(1, edgeId);
                            ps.setLong(2, ownerUserId);
                            removedEdges += ps.executeUpdate();
                        }
                    } else {
                        try (PreparedStatement ps = conn.prepareStatement(
                                "UPDATE kg_edges SET weight = ?, updated_at = ? WHERE edge_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'")) {
                            ps.setInt(1, remaining);
                            ps.setTimestamp(2, Timestamp.from(now));
                            ps.setString(3, edgeId);
                            ps.setLong(4, ownerUserId);
                            ps.executeUpdate();
                        }
                    }
                }

                // 3. Prune orphaned USER_OVERLAY entities or recompute multi-document summaries
                for (String entityId : affectedEntities) {
                    int remChunks = scalarInt(conn,
                            "SELECT COUNT(*) FROM kg_entity_chunk_attr WHERE entity_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'",
                            entityId, ownerUserId);
                    int remMedia = scalarInt(conn,
                            "SELECT COUNT(*) FROM kg_entity_media_links WHERE entity_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'",
                            entityId, ownerUserId);
                    if (remChunks <= 0 && remMedia <= 0) {
                        try (PreparedStatement ps = conn.prepareStatement(
                                "DELETE FROM kg_entities WHERE entity_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'")) {
                            ps.setString(1, entityId);
                            ps.setLong(2, ownerUserId);
                            removedEntities += ps.executeUpdate();
                        }
                    } else {
                        recomputeUserOverlayEntities(conn, ownerUserId, Set.of(entityId), now);
                    }
                }

                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        } catch (Exception ex) {
            log.warn("removeDocumentFromOverlayKg failed for docId={}: {}", docId, ex.getMessage());
        }
        return new OverlayDeleteSummary(removedEntities, removedEdges, removedMediaLinks);
    }

    /**
     * Loads a user's USER_OVERLAY entities, enrichments on SYSTEM entities, incremental edges, and attached media
     * for query-time merging inside AgronomyOntologyGraphService.
     */
    public UserOverlayGraphData loadUserOverlayView(Long ownerUserId) {
        if (dataSource == null || ownerUserId == null || ownerUserId <= 0) {
            return UserOverlayGraphData.empty();
        }
        schema.ensureSchema();
        List<Map<String, Object>> overlayEntities = new ArrayList<>();
        List<Map<String, Object>> overlayEdges = new ArrayList<>();
        Map<String, SystemEntityEnrichment> enrichments = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> mediaByEntity = new LinkedHashMap<>();

        try (Connection conn = dataSource.getConnection()) {
            // 1. User's novel USER_OVERLAY entities
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT entity_id, canonical_name, category, summary, excerpt, chunk_count, doc_count, source_docs_json "
                            + "FROM kg_entities WHERE scope = 'USER_OVERLAY' AND owner_user_id = ? AND invalid_at IS NULL "
                            + "ORDER BY chunk_count DESC LIMIT 80")) {
                ps.setLong(1, ownerUserId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String eid = rs.getString("entity_id");
                        List<String> srcDocs = parseStringList(rs.getString("source_docs_json"));
                        Map<String, Object> meta = new LinkedHashMap<>();
                        meta.put("category", rs.getString("category"));
                        meta.put("scope", SCOPE_USER_OVERLAY);
                        meta.put("chunkCount", rs.getInt("chunk_count"));
                        meta.put("documentCount", rs.getInt("doc_count"));
                        meta.put("sourceDocuments", srcDocs);
                        meta.put("excerpt", safeStr(rs.getString("excerpt")));

                        Map<String, Object> node = new LinkedHashMap<>();
                        node.put("id", eid);
                        node.put("label", rs.getString("canonical_name"));
                        node.put("category", rs.getString("category"));
                        node.put("scope", SCOPE_USER_OVERLAY);
                        node.put("summary", safeStr(rs.getString("summary")));
                        node.put("chunkCount", rs.getInt("chunk_count"));
                        node.put("metadata", meta);
                        overlayEntities.add(node);
                    }
                }
            }

            // 2. Attributions enriching SYSTEM entities (never mutates SYSTEM rows!)
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT a.entity_id, a.doc_title, a.excerpt, a.chunk_id "
                            + "FROM kg_entity_chunk_attr a JOIN user_documents d ON a.doc_id = d.doc_id "
                            + "WHERE a.scope = 'USER_OVERLAY' AND a.owner_user_id = ? AND d.status NOT IN ('DELETING','DELETED') "
                            + "ORDER BY a.created_at DESC LIMIT 300")) {
                ps.setLong(1, ownerUserId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String eid = rs.getString("entity_id");
                        String title = safeStr(rs.getString("doc_title"));
                        String chunkId = safeStr(rs.getString("chunk_id"));
                        String excerpt = sanitizeMediaExcerpt(safeStr(rs.getString("excerpt")), title);
                        boolean isMediaDesc = chunkId.startsWith("med-");
                        SystemEntityEnrichment enr = enrichments.computeIfAbsent(eid, k -> new SystemEntityEnrichment());
                        enr.chunkCount++;
                        if (!title.isEmpty()) enr.docTitles.add(title);
                        if (!excerpt.isEmpty() && (enr.excerpt.isEmpty() || (enr.excerptFromMedia && !isMediaDesc))) {
                            enr.excerpt = excerpt;
                            enr.excerptFromMedia = isMediaDesc;
                        }
                    }
                }
            }

            // 3. Entity-Media links
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT l.entity_id, m.media_id, m.doc_id, d.file_name, m.media_type, m.page_num, m.caption_text, "
                            + "m.detailed_description, m.cos_key, m.bbox_json "
                            + "FROM kg_entity_media_links l "
                            + "JOIN doc_media_units m ON l.media_id = m.media_id "
                            + "JOIN user_documents d ON m.doc_id = d.doc_id "
                            + "WHERE l.scope = 'USER_OVERLAY' AND l.owner_user_id = ? AND d.status NOT IN ('DELETING','DELETED') "
                            + "ORDER BY l.created_at DESC LIMIT 120")) {
                ps.setLong(1, ownerUserId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String eid = rs.getString("entity_id");
                        String cosKey = rs.getString("cos_key");
                        String docTitle = safeStr(rs.getString("file_name"));
                        String cleanCaption = sanitizeMediaExcerpt(safeStr(rs.getString("caption_text")), docTitle);
                        String cleanDesc = sanitizeMediaExcerpt(safeStr(rs.getString("detailed_description")), docTitle);
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("mediaId", rs.getString("media_id"));
                        m.put("docId", rs.getString("doc_id"));
                        m.put("docTitle", docTitle);
                        m.put("mediaType", rs.getString("media_type"));
                        m.put("pageNum", rs.getInt("page_num"));
                        m.put("caption", cleanCaption);
                        m.put("captionText", cleanCaption);
                        m.put("detailedDescription", truncate(cleanDesc, 240));
                        m.put("bboxJson", rs.getString("bbox_json"));
                        m.put("imageUrl", (cosKey != null && !cosKey.isBlank() && cosStorage != null)
                                ? cosStorage.generateSignedGetUrl(cosKey, Duration.ofMinutes(45)) : null);
                        mediaByEntity.computeIfAbsent(eid, k -> new ArrayList<>()).add(m);
                    }
                }
            }

            // 4. Incremental USER_OVERLAY edges
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT edge_id, source_entity_id, target_entity_id, relation_label, weight "
                            + "FROM kg_edges WHERE scope = 'USER_OVERLAY' AND owner_user_id = ? AND invalid_at IS NULL "
                            + "ORDER BY weight DESC LIMIT 80")) {
                ps.setLong(1, ownerUserId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> e = new LinkedHashMap<>();
                        e.put("id", rs.getString("edge_id"));
                        e.put("source", rs.getString("source_entity_id"));
                        e.put("target", rs.getString("target_entity_id"));
                        e.put("label", rs.getString("relation_label"));
                        e.put("weight", rs.getInt("weight"));
                        e.put("scope", SCOPE_USER_OVERLAY);
                        overlayEdges.add(e);
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("loadUserOverlayView failed for user={}: {}", ownerUserId, ex.getMessage());
        }
        return new UserOverlayGraphData(overlayEntities, overlayEdges, enrichments, mediaByEntity);
    }

    /**
     * Expands 1-hop overlay KG entities/relations linked to a matched document figure (mediaId).
     */
    public List<Map<String, Object>> expandOneHopForMedia(Long ownerUserId, String mediaId) {
        if (dataSource == null || ownerUserId == null || mediaId == null || mediaId.isBlank()) return List.of();
        schema.ensureSchema();
        List<Map<String, Object>> rels = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            Set<String> entityIds = new LinkedHashSet<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT DISTINCT entity_id FROM kg_entity_media_links WHERE owner_user_id = ? AND scope = 'USER_OVERLAY' AND media_id = ?")) {
                ps.setLong(1, ownerUserId);
                ps.setString(2, mediaId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) entityIds.add(rs.getString(1));
                }
            }
            if (entityIds.isEmpty()) return List.of();

            Map<String, String> labels = new LinkedHashMap<>();
            for (var t : AgronomyOntologyGraphService.canonicalTerms()) labels.put(t.id(), t.label());
            for (var ref : loadUserOverlayEntities(conn, ownerUserId).values()) labels.put(ref.entityId(), ref.canonicalName());

            for (String eid : entityIds) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT source_entity_id, target_entity_id, relation_label, weight FROM kg_edges "
                                + "WHERE owner_user_id = ? AND scope = 'USER_OVERLAY' AND invalid_at IS NULL "
                                + "AND (source_entity_id = ? OR target_entity_id = ?) ORDER BY weight DESC LIMIT 8")) {
                    ps.setLong(1, ownerUserId);
                    ps.setString(2, eid);
                    ps.setString(3, eid);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String s = rs.getString("source_entity_id");
                            String t = rs.getString("target_entity_id");
                            rels.add(Map.of(
                                    "fromId", s,
                                    "fromLabel", labels.getOrDefault(s, s),
                                    "relation", rs.getString("relation_label"),
                                    "toId", t,
                                    "toLabel", labels.getOrDefault(t, t),
                                    "scope", SCOPE_USER_OVERLAY
                            ));
                        }
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("expandOneHopForMedia failed: {}", ex.getMessage());
        }
        return rels;
    }

    /**
     * Cross-language (CN <-> EN) overlay KG expansion for both text-driven and image-driven queries (P1 #7).
     * Resolves matching entities via bilingual canonical aliases, user overlay entity names/aliases,
     * retrieved USER_OVERLAY document attributions, and matched media links, then returns 1-hop overlay
     * relations and entity-document supplement entries.
     */
    public List<Map<String, Object>> expandOverlayForQueryAndDocs(
            Long ownerUserId,
            String query,
            java.util.Collection<String> matchedDocIds,
            java.util.Collection<String> matchedMediaIds) {
        if (dataSource == null || ownerUserId == null || ownerUserId <= 0) return List.of();
        schema.ensureSchema();
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> dedupKeys = new LinkedHashSet<>();

        try (Connection conn = dataSource.getConnection()) {
            Set<String> seedEntityIds = new LinkedHashSet<>();
            Map<String, String> labels = new LinkedHashMap<>();
            List<AgronomyOntologyGraphService.CanonicalTerm> systemTerms = AgronomyOntologyGraphService.canonicalTerms();
            for (var t : systemTerms) labels.put(t.id(), t.label());

            Map<String, OverlayEntityRef> userEntities = loadUserOverlayEntities(conn, ownerUserId);
            for (var ref : userEntities.values()) labels.put(ref.entityId(), ref.canonicalName());

            // 1. Seed from query matching bilingual canonical terms & user overlay entities/aliases
            if (query != null && !query.isBlank()) {
                for (var t : systemTerms) {
                    if (matchesAny(query, t.aliases())) {
                        seedEntityIds.add(t.id());
                    }
                }
                String lowerQuery = query.toLowerCase(Locale.ROOT);
                for (var ref : userEntities.values()) {
                    if (ref.canonicalName() != null && lowerQuery.contains(ref.canonicalName().toLowerCase(Locale.ROOT))) {
                        seedEntityIds.add(ref.entityId());
                        continue;
                    }
                    for (String al : ref.aliases()) {
                        if (al != null && al.length() >= 2 && lowerQuery.contains(al.toLowerCase(Locale.ROOT))) {
                            seedEntityIds.add(ref.entityId());
                            break;
                        }
                    }
                }
            }

            // 2. Seed from retrieved USER_OVERLAY media links
            if (matchedMediaIds != null && !matchedMediaIds.isEmpty()) {
                for (String mid : matchedMediaIds) {
                    if (mid == null || mid.isBlank()) continue;
                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT DISTINCT entity_id FROM kg_entity_media_links WHERE owner_user_id = ? AND scope = 'USER_OVERLAY' AND media_id = ?")) {
                        ps.setLong(1, ownerUserId);
                        ps.setString(2, mid);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) seedEntityIds.add(rs.getString(1));
                        }
                    }
                }
            }

            // 3. Seed from retrieved USER_OVERLAY documents' entity attributions
            if (matchedDocIds != null && !matchedDocIds.isEmpty()) {
                for (String docId : matchedDocIds) {
                    if (docId == null || docId.isBlank()) continue;
                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT DISTINCT entity_id FROM kg_entity_chunk_attr WHERE owner_user_id = ? AND scope = 'USER_OVERLAY' AND doc_id = ? LIMIT 8")) {
                        ps.setLong(1, ownerUserId);
                        ps.setString(2, docId);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) seedEntityIds.add(rs.getString(1));
                        }
                    }
                }
            }

            if (seedEntityIds.isEmpty()) return List.of();

            // 4. Expand 1-hop USER_OVERLAY edges around seed entities
            for (String eid : seedEntityIds) {
                if (out.size() >= 12) break;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT source_entity_id, target_entity_id, relation_label, weight FROM kg_edges "
                                + "WHERE owner_user_id = ? AND scope = 'USER_OVERLAY' AND invalid_at IS NULL "
                                + "AND (source_entity_id = ? OR target_entity_id = ?) ORDER BY weight DESC LIMIT 6")) {
                    ps.setLong(1, ownerUserId);
                    ps.setString(2, eid);
                    ps.setString(3, eid);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next() && out.size() < 12) {
                            String s = rs.getString("source_entity_id");
                            String t = rs.getString("target_entity_id");
                            String r = rs.getString("relation_label");
                            String key = s + "|" + r + "|" + t;
                            if (!dedupKeys.add(key)) continue;
                            Map<String, Object> edge = new LinkedHashMap<>();
                            edge.put("fromId", s);
                            edge.put("fromLabel", labels.getOrDefault(s, s));
                            edge.put("relation", r);
                            edge.put("toId", t);
                            edge.put("toLabel", labels.getOrDefault(t, t));
                            edge.put("weight", rs.getInt("weight"));
                            edge.put("scope", SCOPE_USER_OVERLAY);
                            out.add(edge);
                        }
                    }
                }
            }

            // 5. If user overlay has entity attributions without co-occurrence edges yet, emit entity-doc supplement links
            if (out.isEmpty()) {
                for (String eid : seedEntityIds) {
                    if (out.size() >= 6) break;
                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT doc_id, doc_title, excerpt FROM kg_entity_chunk_attr "
                                    + "WHERE owner_user_id = ? AND scope = 'USER_OVERLAY' AND entity_id = ? "
                                    + "ORDER BY created_at DESC LIMIT 2")) {
                        ps.setLong(1, ownerUserId);
                        ps.setString(2, eid);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next() && out.size() < 6) {
                                String docTitle = safeStr(rs.getString("doc_title"));
                                String key = eid + "|doc|" + docTitle;
                                if (!dedupKeys.add(key)) continue;
                                Map<String, Object> item = new LinkedHashMap<>();
                                item.put("fromId", eid);
                                item.put("fromLabel", labels.getOrDefault(eid, eid));
                                item.put("relation", "文档补充依据");
                                item.put("toId", rs.getString("doc_id"));
                                item.put("toLabel", docTitle);
                                item.put("excerpt", truncate(safeStr(rs.getString("excerpt")), 140));
                                item.put("scope", SCOPE_USER_OVERLAY);
                                out.add(item);
                            }
                        }
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("expandOverlayForQueryAndDocs failed: {}", ex.getMessage());
        }
        return out;
    }

    // ==================== Helpers ====================

    private ResolvedEntity resolveEntity3Stage(
            String rawName,
            String category,
            List<AgronomyOntologyGraphService.CanonicalTerm> systemTerms,
            Map<String, OverlayEntityRef> existingUserEntities,
            Long ownerUserId) {
        if (rawName == null || rawName.isBlank()) return null;
        String clean = rawName.trim();
        String norm = normName(clean);
        if (norm.length() < 2) return null;

        // Build bilingual candidate fragments from e.g. "李小食心虫 (Plum Fruit Moth)" or "Brown Rot / 褐腐病"
        List<String> variants = splitBilingualVariants(clean);

        // Stage 1: match canonical SYSTEM entity (CN + EN + Latin aliases) -> reuse exact SYSTEM entity_id
        for (var term : systemTerms) {
            String termNorm = normName(term.label());
            for (String v : variants) {
                String vn = normName(v);
                if (vn.equals(termNorm)) {
                    return new ResolvedEntity(term.id(), term.label(), term.category(), true, variants);
                }
                for (String alias : term.aliases()) {
                    String an = normName(alias);
                    if (vn.equals(an) || (an.length() >= 4 && vn.contains(an))) {
                        return new ResolvedEntity(term.id(), term.label(), term.category(), true, variants);
                    }
                }
            }
        }
        // Stage 2: match user's existing USER_OVERLAY entity (canonical name or bilingual alias)
        for (String v : variants) {
            OverlayEntityRef existing = existingUserEntities.get(normName(v));
            if (existing != null) {
                return new ResolvedEntity(existing.entityId(), existing.canonicalName(), existing.category(), false, variants);
            }
        }
        // Stage 3: allocate deterministic USER_OVERLAY entity_id preserving bilingual aliases
        String cat = (category == null || category.isBlank()) ? "source" : category;
        String eid = "usr-onto-" + ownerUserId + "-" + shortHash(norm);
        return new ResolvedEntity(eid, clean, cat, false, variants);
    }

    private List<String> splitBilingualVariants(String raw) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) return List.of();
        set.add(raw.trim());
        // Split on parentheses, slashes, pipes: "李小食心虫 (Plum Fruit Moth)" -> ["李小食心虫", "Plum Fruit Moth"]
        String[] parts = raw.split("[\\(\\)（）/／|]+");
        for (String p : parts) {
            String t = p.trim();
            if (t.length() >= 2) set.add(t);
        }
        return new ArrayList<>(set);
    }

    private Map<String, OverlayEntityRef> loadUserOverlayEntities(Connection conn, Long ownerUserId) throws Exception {
        Map<String, OverlayEntityRef> map = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT entity_id, canonical_name, category, aliases_json FROM kg_entities WHERE scope = 'USER_OVERLAY' AND owner_user_id = ? AND invalid_at IS NULL")) {
            ps.setLong(1, ownerUserId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString("canonical_name");
                    List<String> aliases = parseStringList(rs.getString("aliases_json"));
                    OverlayEntityRef ref = new OverlayEntityRef(rs.getString("entity_id"), name, rs.getString("category"), aliases);
                    map.put(normName(name), ref);
                    for (String al : aliases) {
                        if (al != null && al.trim().length() >= 2) {
                            map.putIfAbsent(normName(al), ref);
                        }
                    }
                }
            }
        }
        return map;
    }

    private void upsertUserOverlayEntityRow(Connection conn, Long ownerUserId, ResolvedEntity entity,
                                            String docTitle, String excerpt, Instant now) throws Exception {
        String rowId = "usr-" + ownerUserId + "-" + entity.entityId();
        boolean exists = scalarInt(conn,
                "SELECT COUNT(*) FROM kg_entities WHERE scope = 'USER_OVERLAY' AND owner_user_id = ? AND entity_id = ?",
                ownerUserId, entity.entityId()) > 0;
        if (!exists) {
            List<String> aliasList = entity.aliases() == null ? List.of() : entity.aliases();
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO kg_entities (row_id, entity_id, scope, owner_user_id, canonical_name, category, aliases_json, summary, excerpt, chunk_count, doc_count, source_docs_json, created_at, updated_at) "
                            + "VALUES (?, ?, 'USER_OVERLAY', ?, ?, ?, ?, ?, ?, 1, 1, ?, ?, ?)")) {
                ps.setString(1, rowId);
                ps.setString(2, entity.entityId());
                ps.setLong(3, ownerUserId);
                ps.setString(4, entity.canonicalName());
                ps.setString(5, entity.category());
                ps.setString(6, mapper.writeValueAsString(aliasList));
                ps.setString(7, "用户农事文档叠加实体 · 源自《" + safeStr(docTitle) + "》");
                ps.setString(8, truncate(excerpt, 300));
                ps.setString(9, mapper.writeValueAsString(docTitle == null ? List.of() : List.of(docTitle)));
                ps.setTimestamp(10, Timestamp.from(now));
                ps.setTimestamp(11, Timestamp.from(now));
                ps.executeUpdate();
            }
        }
    }

    private void upsertUserOverlayEdge(Connection conn, Long ownerUserId, String edgeId, String src, String tgt,
                                       String relation, Instant now) throws Exception {
        boolean exists = scalarInt(conn,
                "SELECT COUNT(*) FROM kg_edges WHERE edge_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'",
                edgeId, ownerUserId) > 0;
        if (!exists) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO kg_edges (edge_id, scope, owner_user_id, source_entity_id, target_entity_id, relation_label, weight, created_at, updated_at) "
                            + "VALUES (?, 'USER_OVERLAY', ?, ?, ?, ?, 1, ?, ?)")) {
                ps.setString(1, edgeId);
                ps.setLong(2, ownerUserId);
                ps.setString(3, src);
                ps.setString(4, tgt);
                ps.setString(5, relation);
                ps.setTimestamp(6, Timestamp.from(now));
                ps.setTimestamp(7, Timestamp.from(now));
                ps.executeUpdate();
            }
        }
    }

    private void insertEntityChunkAttr(Connection conn, Long ownerUserId, String entityId, String docId,
                                       String chunkId, String docTitle, String excerpt, Instant now) throws Exception {
        String attrId = "ea-" + shortHash(ownerUserId + "|" + entityId + "|" + chunkId);
        if (scalarInt(conn, "SELECT COUNT(*) FROM kg_entity_chunk_attr WHERE attr_id = ?", attrId) > 0) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO kg_entity_chunk_attr (attr_id, owner_user_id, scope, entity_id, doc_id, chunk_id, doc_title, excerpt, created_at) "
                        + "VALUES (?, ?, 'USER_OVERLAY', ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, attrId);
            ps.setLong(2, ownerUserId);
            ps.setString(3, entityId);
            ps.setString(4, docId);
            ps.setString(5, chunkId);
            ps.setString(6, truncate(docTitle, 255));
            ps.setString(7, truncate(excerpt, 300));
            ps.setTimestamp(8, Timestamp.from(now));
            ps.executeUpdate();
        }
    }

    private void insertEdgeChunkAttr(Connection conn, Long ownerUserId, String edgeId, String docId,
                                     String chunkId, Instant now) throws Exception {
        String attrId = "ra-" + shortHash(ownerUserId + "|" + edgeId + "|" + chunkId);
        if (scalarInt(conn, "SELECT COUNT(*) FROM kg_edge_chunk_attr WHERE attr_id = ?", attrId) > 0) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO kg_edge_chunk_attr (attr_id, owner_user_id, scope, edge_id, doc_id, chunk_id, created_at) "
                        + "VALUES (?, ?, 'USER_OVERLAY', ?, ?, ?, ?)")) {
            ps.setString(1, attrId);
            ps.setLong(2, ownerUserId);
            ps.setString(3, edgeId);
            ps.setString(4, docId);
            ps.setString(5, chunkId);
            ps.setTimestamp(6, Timestamp.from(now));
            ps.executeUpdate();
        }
    }

    private void insertEntityMediaLink(Connection conn, Long ownerUserId, String entityId, String docId,
                                       String mediaId, String note, Instant now) throws Exception {
        String linkId = "em-" + shortHash(ownerUserId + "|" + entityId + "|" + mediaId);
        if (scalarInt(conn, "SELECT COUNT(*) FROM kg_entity_media_links WHERE link_id = ?", linkId) > 0) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO kg_entity_media_links (link_id, owner_user_id, scope, entity_id, doc_id, media_id, relation_note, created_at) "
                        + "VALUES (?, ?, 'USER_OVERLAY', ?, ?, ?, ?, ?)")) {
            ps.setString(1, linkId);
            ps.setLong(2, ownerUserId);
            ps.setString(3, entityId);
            ps.setString(4, docId);
            ps.setString(5, mediaId);
            ps.setString(6, truncate(note, 255));
            ps.setTimestamp(7, Timestamp.from(now));
            ps.executeUpdate();
        }
    }

    private void recomputeUserOverlayEntities(Connection conn, Long ownerUserId, Set<String> entityIds, Instant now) throws Exception {
        for (String eid : entityIds) {
            int chunks = 0;
            Set<String> docs = new LinkedHashSet<>();
            String bestExcerpt = "";
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT doc_title, excerpt FROM kg_entity_chunk_attr WHERE entity_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY' ORDER BY created_at DESC")) {
                ps.setString(1, eid);
                ps.setLong(2, ownerUserId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        chunks++;
                        String dt = safeStr(rs.getString("doc_title"));
                        if (!dt.isEmpty()) docs.add(dt);
                        if (bestExcerpt.isEmpty()) bestExcerpt = safeStr(rs.getString("excerpt"));
                    }
                }
            }
            List<String> docList = new ArrayList<>(docs);
            if (docList.size() > 6) docList = docList.subList(0, 6);
            String summary = "用户个人叠加实体 · 源自 " + docs.size() + " 篇个人农事文档（" + chunks + " 条知识切片）";
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE kg_entities SET chunk_count = ?, doc_count = ?, source_docs_json = ?, summary = ?, excerpt = ?, updated_at = ? "
                            + "WHERE entity_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'")) {
                ps.setInt(1, chunks);
                ps.setInt(2, docs.size());
                ps.setString(3, mapper.writeValueAsString(docList));
                ps.setString(4, summary);
                ps.setString(5, truncate(bestExcerpt, 300));
                ps.setTimestamp(6, Timestamp.from(now));
                ps.setString(7, eid);
                ps.setLong(8, ownerUserId);
                ps.executeUpdate();
            }
        }
    }

    private void recomputeUserOverlayEdges(Connection conn, Long ownerUserId, Set<String> edgeIds, Instant now) throws Exception {
        for (String edgeId : edgeIds) {
            int weight = Math.max(1, scalarInt(conn,
                    "SELECT COUNT(*) FROM kg_edge_chunk_attr WHERE edge_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'",
                    edgeId, ownerUserId));
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE kg_edges SET weight = ?, updated_at = ? WHERE edge_id = ? AND owner_user_id = ? AND scope = 'USER_OVERLAY'")) {
                ps.setInt(1, weight);
                ps.setTimestamp(2, Timestamp.from(now));
                ps.setString(3, edgeId);
                ps.setLong(4, ownerUserId);
                ps.executeUpdate();
            }
        }
    }

    private boolean isDocDeleting(Connection conn, String docId, Long ownerUserId) {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT status FROM user_documents WHERE doc_id = ? AND owner_user_id = ?")) {
            ps.setString(1, docId);
            ps.setLong(2, ownerUserId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return true;
                String st = rs.getString(1);
                return "DELETING".equals(st) || "DELETED".equals(st);
            }
        } catch (Exception ex) {
            return false;
        }
    }

    private int scalarInt(Connection conn, String sql, Object... args) throws Exception {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                if (args[i] instanceof Long l) ps.setLong(i + 1, l);
                else ps.setString(i + 1, String.valueOf(args[i]));
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private boolean matchesAny(String text, List<String> aliases) {
        if (text == null || aliases == null) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        for (String a : aliases) {
            if (a != null && !a.isBlank() && lower.contains(a.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    private String relationBetween(String catA, String catB) {
        if ("phenology".equals(catA) && "disease".equals(catB)) return "易发于";
        if ("phenology".equals(catA) && "action".equals(catB)) return "核心农事";
        if ("action".equals(catA) && "source".equals(catB)) return "推荐处方";
        if ("disease".equals(catA) && "source".equals(catB)) return "推荐防治";
        if ("disease".equals(catA) && "action".equals(catB)) return "防控措施";
        return null;
    }

    private String overlayEdgeId(Long ownerUserId, String src, String tgt, String rel) {
        return "usr-edge-" + ownerUserId + "-" + shortHash(src + "->" + tgt + ":" + rel);
    }

    private String excerptFor(String content, String needle) {
        if (content == null || content.isBlank()) return "";
        String clean = sanitizeMediaExcerpt(content.replaceAll("\\s+", " ").trim(), "");
        int idx = needle == null ? -1 : clean.indexOf(needle);
        if (idx < 0) return truncate(clean, 140);
        int start = Math.max(0, idx - 30);
        int end = Math.min(clean.length(), idx + 110);
        return clean.substring(start, end);
    }

    private String sanitizeMediaExcerpt(String raw, String docTitle) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.replaceAll("^\\[(?:PHOTO|CHART|DIAGRAM|TABLE)\\s*·\\s*第\\d+页\\]\\s*", "").trim();
        if (docTitle != null && !docTitle.isBlank()) {
            String escaped = Pattern.quote(docTitle);
            s = s.replaceAll("《" + escaped + "》[：:\\s]*《?" + escaped + "》?", "《" + docTitle + "》");
            s = s.replaceAll("(?:" + escaped + "\\s*){2,}", docTitle + " ");
        }
        return s.replaceAll("\\s+", " ").trim();
    }

    private String normName(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s\\-_·]+", "");
    }

    private String shortHash(String input) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception ex) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return mapper.readValue(json, new TypeReference<>() {});
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String safeStr(String s) { return s == null ? "" : s.trim(); }
    private String truncate(String s, int max) { return s == null ? "" : (s.length() <= max ? s : s.substring(0, max)); }

    private record OverlayEntityRef(String entityId, String canonicalName, String category, List<String> aliases) {}
    private record ResolvedEntity(String entityId, String canonicalName, String category, boolean isSystem, List<String> aliases) {}

    public record ChunkInput(String chunkId, int pageNum, String content) {}
    public record MediaInput(String mediaId, String mediaType, String caption, String description) {}
    public record OverlayIndexSummary(int entityAttributions, int edgeAttributions, int mediaLinks) {}
    public record OverlayDeleteSummary(int removedEntities, int removedEdges, int removedMediaLinks) {}

    public static final class SystemEntityEnrichment {
        public int chunkCount = 0;
        public final LinkedHashSet<String> docTitles = new LinkedHashSet<>();
        public String excerpt = "";
        public boolean excerptFromMedia = false;
    }

    public record UserOverlayGraphData(
            List<Map<String, Object>> overlayEntities,
            List<Map<String, Object>> overlayEdges,
            Map<String, SystemEntityEnrichment> systemEnrichments,
            Map<String, List<Map<String, Object>>> mediaByEntity
    ) {
        public static UserOverlayGraphData empty() {
            return new UserOverlayGraphData(List.of(), List.of(), Map.of(), Map.of());
        }
    }
}
