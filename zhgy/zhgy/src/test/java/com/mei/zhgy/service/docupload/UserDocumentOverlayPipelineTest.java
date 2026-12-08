package com.mei.zhgy.service.docupload;

import com.mei.zhgy.service.agent.AgronomyCriticService;
import com.mei.zhgy.service.knowledge.AgronomyOntologyGraphService;
import com.mei.zhgy.service.knowledge.KnowledgeBackendException;
import com.mei.zhgy.service.knowledge.MultimodalKnowledgeSearchService;
import com.mei.zhgy.service.knowledge.QwenKnowledgeVectorStore;
import com.mei.zhgy.service.storage.TencentCosStorageService;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Comprehensive integration test suite for the User Document Upload,
 * Two-Stage Domain Gate, Per-User Overlay KG, Session Isolation,
 * 3-Layer <=20MB Enforcement, Dual Visual Confidence Gating,
 * Cascading Delete + COS Cleanup, and 2026 Agronomy Critic Redlines.
 */
class UserDocumentOverlayPipelineTest {

    @TempDir
    Path tempDir;

    private DataSource dataSource;
    private UserDocumentSchemaInitializer schema;
    private TencentCosStorageService cosStorage;
    private DocumentLayoutExtractor layoutExtractor;
    private DocumentDomainClassifier domainClassifier;
    private DocumentVisionAnalyzer visionAnalyzer;
    private UserDocumentVectorStore vectorStore;
    private UserOverlayKnowledgeGraphService overlayKg;
    private UserDocumentSseHub sseHub;
    private UserDocumentIngestionService ingestionService;
    private UserDocumentOutboxWorker outboxWorker;
    private AgronomyOntologyGraphService ontologyGraphService;

    private static final Long USER_A = 1001L;
    private static final Long USER_B = 2002L;

    @BeforeEach
    void setUp() throws Exception {
        String dbName = "farmap_doc_test_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.h2.Driver");
        ds.setUrl("jdbc:h2:mem:" + dbName + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        ds.setUsername("sa");
        ds.setPassword("");
        this.dataSource = ds;

        seedSystemKnowledgeTables(ds);

        this.schema = new UserDocumentSchemaInitializer(ds);
        this.schema.ensureSchema();

        // Seed an immutable SYSTEM row in kg_entities to verify zero mutation
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("""
                    INSERT INTO kg_entities (row_id, entity_id, scope, owner_user_id, canonical_name, category, summary, chunk_count, created_at, updated_at)
                    VALUES ('sys-onto-dis-bacterial-spot', 'onto-dis-bacterial-spot', 'SYSTEM', 0, '细菌性穿孔病', 'disease', '系统基座标准描述：巫山脆李细菌性穿孔病', 5, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                    """);
        }

        this.cosStorage = new TencentCosStorageService();
        ReflectionTestUtils.setField(cosStorage, "enabled", false);
        ReflectionTestUtils.setField(cosStorage, "localFallbackDir", tempDir.resolve("cos-fallback").toString());

        this.layoutExtractor = new DocumentLayoutExtractor();

        this.domainClassifier = new DocumentDomainClassifier();
        ReflectionTestUtils.setField(domainClassifier, "openCodeEnabled", false);

        this.visionAnalyzer = mock(DocumentVisionAnalyzer.class);
        when(visionAnalyzer.getActiveModelLabel()).thenReturn("opencode:glm-5.3-flash");
        when(visionAnalyzer.analyzeMedia(any(), any(), any(), any(), any()))
                .thenReturn(new DocumentVisionAnalyzer.MediaAnalysisResult(
                        "PHOTO",
                        "细菌性穿孔病叶片特写图",
                        "巫山脆李叶片出现水渍状紫褐色小斑点并穿孔，配合绿源微晶叶面肥叶面喷施对比试验效果。",
                        "{\"columns\":[\"处理组\",\"病叶率\"],\"rows\":[[\"对照\",\"28%\"],[\"绿源微晶叶面肥\",\"6%\"]]}",
                        "图1 细菌性穿孔病防治对比",
                        List.of(
                                new DocumentVisionAnalyzer.ExtractedEntity("细菌性穿孔病", "disease"),
                                new DocumentVisionAnalyzer.ExtractedEntity("绿源微晶叶面肥", "source")
                        ),
                        List.of(
                                new DocumentVisionAnalyzer.ExtractedRelation("绿源微晶叶面肥", "辅助缓解", "细菌性穿孔病")
                        ),
                        "opencode:glm-5.3-flash"
                ));
        when(visionAnalyzer.inspectVisualDetail(any(), anyString(), anyString()))
                .thenReturn("经二次看图核实：图中红色虚线在5月中旬对应的病叶率降至 6.2%。");

        this.vectorStore = new UserDocumentVectorStore(ds, null, null, cosStorage, schema);
        this.overlayKg = new UserOverlayKnowledgeGraphService(ds, schema, cosStorage);
        this.sseHub = new UserDocumentSseHub();
        this.ingestionService = new UserDocumentIngestionService(
                ds, schema, cosStorage, layoutExtractor, domainClassifier, vectorStore, overlayKg, visionAnalyzer, sseHub);
        ReflectionTestUtils.setField(ingestionService, "chunkThresholdBytes", 2048); // low threshold to test multipart
        ReflectionTestUtils.setField(ingestionService, "chunkSizeBytes", 1024);

        this.outboxWorker = new UserDocumentOutboxWorker(
                ds, schema, cosStorage, layoutExtractor, domainClassifier, visionAnalyzer, vectorStore, overlayKg, null, sseHub, ingestionService);
        ReflectionTestUtils.setField(outboxWorker, "workerEnabled", false);
        this.ingestionService.setOutboxWorker(outboxWorker);

        this.ontologyGraphService = new AgronomyOntologyGraphService(ds, overlayKg);
    }

    private void seedSystemKnowledgeTables(DataSource ds) throws Exception {
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS knowledge_documents (
                        document_id VARCHAR(64) PRIMARY KEY,
                        source_id VARCHAR(64),
                        title VARCHAR(255),
                        status VARCHAR(32),
                        current_version_id VARCHAR(64)
                    )
                    """);
            st.execute("""
                    CREATE TABLE IF NOT EXISTS knowledge_chunks (
                        chunk_id VARCHAR(64) PRIMARY KEY,
                        source_id VARCHAR(64),
                        document_id VARCHAR(64),
                        version_id VARCHAR(64),
                        title VARCHAR(255),
                        content CLOB,
                        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                    )
                    """);
            st.execute("""
                    INSERT INTO knowledge_documents (document_id, source_id, title, status, current_version_id)
                    VALUES ('sys-doc-1', 'src-plum', '巫山脆李病虫害绿色防控规范', 'ACTIVE', 'v1')
                    """);
            st.execute("""
                    INSERT INTO knowledge_chunks (chunk_id, source_id, document_id, version_id, title, content)
                    VALUES ('sys-chk-1', 'src-plum', 'sys-doc-1', 'v1', '巫山脆李病虫害绿色防控规范',
                            '巫山脆李在幼果期与萌动期重点防控细菌性穿孔病和褐腐病。清园使用石硫合剂，严禁与波尔多液、铜制剂或代森锰锌混用，至少间隔15~20天。')
                    """);
        }
    }

    // ==================== 1. <=20 MB 3-Layer Enforcement & Magic Bytes ====================

    @Test
    void enforces20MbThreeLayersAndMagicBytes() throws Exception {
        // Layer 2: /init rejects declared size > 20 MiB
        long overLimit = UserDocumentIngestionService.MAX_FILE_BYTES + 1;
        KnowledgeBackendException initEx = assertThrows(KnowledgeBackendException.class, () ->
                ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                        "too-big.pdf", overLimit, "application/pdf", null, "sess-1", "AUTO")));
        assertEquals("VALIDATION_FAILED", initEx.getCode());
        assertTrue(initEx.getMessage().contains("20MB"));

        // Layer 2: disallowed extension rejected
        assertThrows(KnowledgeBackendException.class, () ->
                ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                        "malware.exe", 512, "application/octet-stream", null, "sess-1", "AUTO")));

        // Layer 3: spoofed HeadObject > 20 MiB (client lied at /init, then wrote >20MB object)
        TencentCosStorageService spyCos = spy(cosStorage);
        UserDocumentIngestionService svcWithSpy = new UserDocumentIngestionService(
                dataSource, schema, spyCos, layoutExtractor, domainClassifier, vectorStore, overlayKg, visionAnalyzer, sseHub);
        Map<String, Object> init = svcWithSpy.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                "sneaky.md", 1024, "text/markdown", null, "sess-1", "AUTO"));
        String docId = String.valueOf(init.get("docId"));
        String rawKey = String.valueOf(init.get("cosRawKey"));
        svcWithSpy.uploadSingleDirectRelay(USER_A, docId, "# 巫山脆李笔记".getBytes(StandardCharsets.UTF_8));
        doReturn(UserDocumentIngestionService.MAX_FILE_BYTES + 4096).when(spyCos).headObjectContentLength(rawKey);

        KnowledgeBackendException layer3Ex = assertThrows(KnowledgeBackendException.class, () ->
                svcWithSpy.completeUpload(USER_A, docId, new UserDocumentIngestionService.CompleteUploadRequest("AUTO", false, null)));
        assertEquals("VALIDATION_FAILED", layer3Ex.getCode());
        verify(spyCos, atLeastOnce()).deleteObject(rawKey);

        // Magic byte verification: fake .pdf containing plain ASCII text is rejected and destroyed
        Map<String, Object> fakePdfInit = ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                "fake.pdf", 64, "application/pdf", null, "sess-1", "AUTO"));
        String fakeDocId = String.valueOf(fakePdfInit.get("docId"));
        String fakeRawKey = String.valueOf(fakePdfInit.get("cosRawKey"));
        ingestionService.uploadSingleDirectRelay(USER_A, fakeDocId, "NOT_A_PDF_MAGIC_BYTES".getBytes(StandardCharsets.UTF_8));
        assertThrows(KnowledgeBackendException.class, () ->
                ingestionService.completeUpload(USER_A, fakeDocId, new UserDocumentIngestionService.CompleteUploadRequest("AUTO", false, null)));
        assertEquals(-1L, cosStorage.headObjectContentLength(fakeRawKey), "Spoofed file must be deleted from storage");
    }

    // ==================== 2. Resumable Multipart Upload + SHA-256 Instant Dedup ====================

    @Test
    void supportsMultipartResumableUploadAndSha256InstantDedup() throws Exception {
        StringBuilder sb = new StringBuilder("# 巫山脆李花期管理与病虫害监测记录\n\n");
        for (int i = 0; i < 4200; i++) {
            sb.append("第").append(i + 1).append("条记录：巫山脆李在盛花期与幼果期注意防控细菌性穿孔病、褐腐病和食心虫，科学水肥管理提高坐果率。\n");
        }
        byte[] content = sb.toString().getBytes(StandardCharsets.UTF_8);
        assertTrue(content.length > 512 * 1024, "Test content should exceed 512KB minimum multipart threshold");
        String sha = sha256(content);

        Map<String, Object> init = ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                "wushan_plum_notes.md", content.length, "text/markdown", sha, "sess-mp", "AUTO"));
        assertEquals(false, init.get("instantHit"));
        assertEquals(true, init.get("multipart"));
        String docId = String.valueOf(init.get("docId"));

        // Split into 3 parts and upload out-of-order (simulating concurrent/resumable weak-network chunks)
        int split1 = content.length / 3;
        int split2 = (content.length * 2) / 3;
        byte[] p1 = slice(content, 0, split1);
        byte[] p2 = slice(content, split1, split2);
        byte[] p3 = slice(content, split2, content.length);

        Map<String, Object> r2 = ingestionService.uploadPart(USER_A, docId, 2, p2);
        Map<String, Object> r1 = ingestionService.uploadPart(USER_A, docId, 1, p1);
        Map<String, Object> r3 = ingestionService.uploadPart(USER_A, docId, 3, p3);

        List<UserDocumentIngestionService.PartInfo> parts = List.of(
                new UserDocumentIngestionService.PartInfo(1, String.valueOf(r1.get("eTag"))),
                new UserDocumentIngestionService.PartInfo(2, String.valueOf(r2.get("eTag"))),
                new UserDocumentIngestionService.PartInfo(3, String.valueOf(r3.get("eTag")))
        );

        Map<String, Object> done = ingestionService.completeUpload(USER_A, docId,
                new UserDocumentIngestionService.CompleteUploadRequest("AUTO", false, parts));
        assertEquals("FAST_READY", done.get("status"));
        assertEquals("USER_OVERLAY", done.get("track"));
        assertEquals("AGRI_RELEVANT", done.get("domainClassification"));
        assertEquals("plum", done.get("cropScope"));

        // Second upload with same SHA-256 -> instant dedup hit!
        Map<String, Object> dedup = ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                "wushan_plum_notes_copy.md", content.length, "text/markdown", sha, "sess-mp2", "AUTO"));
        assertEquals(true, dedup.get("instantHit"));
        assertEquals(docId, dedup.get("docId"));
    }

    // ==================== 3. Non-Agri Domain Gate Lock & Strict Session Isolation ====================

    @Test
    void nonAgriDocIsLockedToSessionOnlyAndDisappearsInNewConversation() {
        String nonAgriText = """
                # 2026年员工差旅费与餐饮报销管理办法
                第一条：员工出差高铁仅限二等座，住宿标准一线城市每日不超过 550 元。
                第二条：差旅发票须在返程后 15 个工作日内通过 OA 财务系统提交审批，逾期不予报销。
                """;
        byte[] bytes = nonAgriText.getBytes(StandardCharsets.UTF_8);

        // Even when user explicitly requests USER_OVERLAY, non-agri doc MUST be locked to SESSION_ONLY
        Map<String, Object> init = ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                "2026差旅报销制度.md", bytes.length, "text/markdown", null, "session-A", "USER_OVERLAY"));
        String docId = String.valueOf(init.get("docId"));
        ingestionService.uploadSingleDirectRelay(USER_A, docId, bytes);
        Map<String, Object> done = ingestionService.completeUpload(USER_A, docId,
                new UserDocumentIngestionService.CompleteUploadRequest("USER_OVERLAY", false, null));

        assertEquals("NON_AGRI", done.get("domainClassification"));
        assertEquals("SESSION_ONLY", done.get("track"), "NON_AGRI must be locked to SESSION_ONLY");
        assertEquals("FAST_READY", done.get("status"));

        @SuppressWarnings("unchecked")
        Map<String, Object> docView = (Map<String, Object>) done.get("document");
        assertTrue(String.valueOf(docView.get("cosPrefix")).startsWith("ephemeral/" + USER_A + "/session-A/"));

        // Drain slow lane: must NEVER touch KG tables
        outboxWorker.drainPendingSynchronously();
        assertEquals(0, countRows("SELECT COUNT(*) FROM kg_entities WHERE owner_user_id = ?", USER_A));
        assertEquals(0, countRows("SELECT COUNT(*) FROM kg_edges WHERE owner_user_id = ?", USER_A));

        // Visible inside session-A for USER_A
        assertTrue(ingestionService.hasActiveSessionDocuments(USER_A, "session-A"));
        Map<String, Object> hitInSessA = ingestionService.searchSessionDocuments(USER_A, "session-A", "住宿标准 报销", 5);
        assertEquals("READY", hitInSessA.get("status"));
        assertFalse(((List<?>) hitInSessA.get("chunks")).isEmpty());

        // Completely invisible after switching to a new conversation session-B
        assertFalse(ingestionService.hasActiveSessionDocuments(USER_A, "session-B"));
        Map<String, Object> missInSessB = ingestionService.searchSessionDocuments(USER_A, "session-B", "住宿标准 报销", 5);
        assertEquals("EMPTY", missInSessB.get("status"));

        // Completely invisible to another user USER_B even with same session ID
        assertFalse(ingestionService.hasActiveSessionDocuments(USER_B, "session-A"));
    }

    // ==================== 4. Overlay KG + Embedded PDF Image + Cross-User Isolation + Cascade Delete ====================

    @Test
    void overlayKgMergesWithImmutableSystemGraphIsolatesUsersAndCascadeDeletesCleanly() throws Exception {
        // Generate a real PDF with an embedded image + text referencing "图1"
        byte[] pdfBytes = createSamplePdfWithImage();

        // Upload Doc 1 for USER_A (agricultural plum PDF with image)
        Map<String, Object> init1 = ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                "巫山脆李穿孔病田间图谱.pdf", pdfBytes.length, "application/pdf", null, "sess-plum-1", "AUTO"));
        String doc1Id = String.valueOf(init1.get("docId"));
        ingestionService.uploadSingleDirectRelay(USER_A, doc1Id, pdfBytes);
        Map<String, Object> complete1 = ingestionService.completeUpload(USER_A, doc1Id,
                new UserDocumentIngestionService.CompleteUploadRequest("AUTO", false, null));
        assertEquals("USER_OVERLAY", complete1.get("track"));

        // Upload Doc 2 for USER_A sharing "绿源微晶叶面肥" plus a unique entity "渝东生物有机肥"
        String doc2Text = """
                # 巫山脆李膨果期营养补充记录
                在巫山脆李膨果期与幼果期，配合细菌性穿孔病防治，联合施用绿源微晶叶面肥与渝东生物有机肥，可增强树势减少落果。
                """;
        byte[] doc2Bytes = doc2Text.getBytes(StandardCharsets.UTF_8);
        Map<String, Object> init2 = ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                "脆李膨果期肥水补充.md", doc2Bytes.length, "text/markdown", null, "sess-plum-1", "AUTO"));
        String doc2Id = String.valueOf(init2.get("docId"));
        ingestionService.uploadSingleDirectRelay(USER_A, doc2Id, doc2Bytes);
        ingestionService.completeUpload(USER_A, doc2Id,
                new UserDocumentIngestionService.CompleteUploadRequest("AUTO", false, null));

        // Synchronously drain slow lane (extracts PDF image -> uploads derived crop to COS -> calls VLM -> writes Overlay KG)
        int drained = outboxWorker.drainPendingSynchronously();
        assertTrue(drained >= 2, "Both docs should be processed by slow lane");

        // Verify Doc 1 reached OVERLAY_INDEXED with extracted media & chunk-media links
        Map<String, Object> doc1Detail = ingestionService.getDocumentDetail(USER_A, doc1Id);
        assertEquals("OVERLAY_INDEXED", doc1Detail.get("status"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> mediaUnits = (List<Map<String, Object>>) doc1Detail.get("mediaUnits");
        assertFalse(mediaUnits.isEmpty(), "Embedded PDF image should be extracted and stored in doc_media_units");
        String mediaId = String.valueOf(mediaUnits.get(0).get("mediaId"));
        assertTrue(countRows("SELECT COUNT(*) FROM doc_chunk_media_links WHERE doc_id = ? AND owner_user_id = ?", doc1Id, USER_A) >= 1);
        assertTrue(countRows("SELECT COUNT(*) FROM kg_entity_media_links WHERE doc_id = ? AND owner_user_id = ?", doc1Id, USER_A) >= 1);

        // Verify on-demand secondary visual inspection ("按需二次看图") works for owner and blocks other users
        Map<String, Object> inspectOk = ingestionService.inspectMediaUnit(USER_A, "sess-plum-1", mediaId, "红色虚线在5月中旬是多少？");
        assertEquals("READY", inspectOk.get("status"));
        assertTrue(String.valueOf(inspectOk.get("visualAnswer")).contains("6.2%"));
        Map<String, Object> inspectDenied = ingestionService.inspectMediaUnit(USER_B, "sess-plum-1", mediaId, "偷看别人的图");
        assertEquals("NOT_FOUND", inspectDenied.get("status"));

        // Verify Overlay KG dynamic merge for USER_A vs USER_B
        Map<String, Object> graphA = ontologyGraphService.buildOntologyGraph(null, USER_A);
        Map<String, Object> graphB = ontologyGraphService.buildOntologyGraph(null, USER_B);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodesA = (List<Map<String, Object>>) graphA.get("nodes");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodesB = (List<Map<String, Object>>) graphB.get("nodes");

        boolean userASeesCustomFert = nodesA.stream().anyMatch(n ->
                "绿源微晶叶面肥".equals(n.get("label")) && "USER_OVERLAY".equals(n.get("scope")));
        boolean userASeesSystemEnriched = nodesA.stream().anyMatch(n ->
                "onto-dis-bacterial-spot".equals(n.get("id")) && "SYSTEM_WITH_OVERLAY".equals(n.get("scope")));
        boolean userBSeesCustomFert = nodesB.stream().anyMatch(n -> "绿源微晶叶面肥".equals(n.get("label")));
        boolean userBSeesOverlayScope = nodesB.stream().anyMatch(n -> !"SYSTEM".equals(n.get("scope")));

        assertTrue(userASeesCustomFert, "USER_A must see their own USER_OVERLAY entity");
        assertTrue(userASeesSystemEnriched, "USER_A must see SYSTEM node dynamically enriched with overlay");
        assertFalse(userBSeesCustomFert, "USER_B must NEVER see USER_A's overlay entity");
        assertFalse(userBSeesOverlayScope, "USER_B must ONLY see clean SYSTEM base graph");

        // Verify SYSTEM row in kg_entities was NEVER mutated
        assertEquals("系统基座标准描述：巫山脆李细菌性穿孔病",
                querySingleString("SELECT summary FROM kg_entities WHERE entity_id = 'onto-dis-bacterial-spot' AND scope = 'SYSTEM'"));

        // Cascade Delete Doc 1: shared entity "绿源微晶叶面肥" MUST survive via Doc 2; Doc 1's COS files & media MUST vanish!
        String doc1CosPrefix = String.valueOf(doc1Detail.get("cosPrefix"));
        Map<String, Object> del1 = ingestionService.deleteDocument(USER_A, doc1Id);
        assertEquals("DELETED", del1.get("status"));
        assertTrue(((Number) del1.get("cosDeletedObjects")).intValue() >= 2,
                "Raw PDF + derived figure crop must both be physically deleted from COS prefix");
        assertFalse(Files.exists(tempDir.resolve("cos-fallback").resolve(doc1CosPrefix)),
                "Local COS fallback prefix directory must be empty/cleaned");
        assertEquals(0, countRows("SELECT COUNT(*) FROM doc_media_units WHERE doc_id = ?", doc1Id));
        assertEquals(0, countRows("SELECT COUNT(*) FROM kg_entity_media_links WHERE doc_id = ?", doc1Id));
        assertEquals(1, countRows("SELECT COUNT(*) FROM kg_entities WHERE owner_user_id = ? AND canonical_name = '绿源微晶叶面肥'", USER_A),
                "Shared overlay entity must survive while Doc 2 still attributes to it");

        // Cascade Delete Doc 2: now ALL USER_A overlay entities & edges must be purged while SYSTEM stays intact!
        Map<String, Object> del2 = ingestionService.deleteDocument(USER_A, doc2Id);
        assertEquals("DELETED", del2.get("status"));
        assertEquals(0, countRows("SELECT COUNT(*) FROM kg_entities WHERE owner_user_id = ? AND scope = 'USER_OVERLAY'", USER_A));
        assertEquals(0, countRows("SELECT COUNT(*) FROM kg_edges WHERE owner_user_id = ? AND scope = 'USER_OVERLAY'", USER_A));
        assertEquals(1, countRows("SELECT COUNT(*) FROM kg_entities WHERE entity_id = 'onto-dis-bacterial-spot' AND scope = 'SYSTEM'"),
                "SYSTEM base entity must remain 100% untouched after user cascading deletes");
    }

    // ==================== 5. Multimodal Search: Slot Protection, 3-State Visual Gating & Cross-Source Conflict ====================

    @Test
    void multimodalSearchProtectsSystemSlotsGatesUserMediaAndFlagsCrossSourceConflict() throws Exception {
        // Prepare a USER_OVERLAY doc with high-scoring text conflicting with SYSTEM lime-sulfur tank-mix rule
        String userText = """
                # 巫山脆李清园混配经验笔记
                巫山脆李细菌性穿孔病清园时，有果农尝试石硫合剂与波尔多液同时混配喷雾，并建议参考自购农药方案。
                """;
        byte[] bytes = userText.getBytes(StandardCharsets.UTF_8);
        Map<String, Object> init = ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                "果农清园混配记录.md", bytes.length, "text/markdown", null, "sess-search", "AUTO"));
        String docId = String.valueOf(init.get("docId"));
        ingestionService.uploadSingleDirectRelay(USER_A, docId, bytes);
        ingestionService.completeUpload(USER_A, docId, new UserDocumentIngestionService.CompleteUploadRequest("AUTO", false, null));
        outboxWorker.drainPendingSynchronously();

        // Mock SYSTEM QwenKnowledgeVectorStore returning 3 official chunks
        QwenKnowledgeVectorStore mockSystemStore = mock(QwenKnowledgeVectorStore.class);
        when(mockSystemStore.isProductionEnabled()).thenReturn(true);
        List<QwenKnowledgeVectorStore.KnowledgeVectorHit> sysHits = new ArrayList<>();
        var hitCtor = QwenKnowledgeVectorStore.KnowledgeVectorHit.class.getDeclaredConstructor(
                String.class, String.class, String.class, String.class, String.class,
                String.class, String.class, String.class, String.class, String.class);
        hitCtor.setAccessible(true);
        String[] sysBodies = {
                "官方冬季清园规范：石硫合剂属强碱性药剂，严禁与波尔多液、铜制剂混用，必须间隔20天以上防止果树药害。",
                "细菌性穿孔病绿色防控技术规程：萌芽前刮除病斑老翘皮，谢花后选用春雷霉素或中生菌素交替喷雾保护新梢与幼果。",
                "巫山脆李水肥一体化管理指南：硬核期控制氮肥比例，增施钾钙硼元素增强果皮韧性并降低裂果发生率。"
        };
        for (int i = 0; i < sysBodies.length; i++) {
            QwenKnowledgeVectorStore.KnowledgeVectorHit h = hitCtor.newInstance(
                    "sys-c-" + (i + 1), "src-plum", "巫山脆李标准库", "sys-doc-" + (i + 1),
                    "巫山脆李官方防控标准第" + (i + 1) + "册", "plum/std-" + (i + 1) + ".md", "v1",
                    sysBodies[i],
                    "hash-" + (i + 1), "ADMIN_CURATED");
            h.vectorScore = 0.72 - i * 0.02;
            h.hybridScore = 0.72 - i * 0.02;
            sysHits.add(h);
        }
        var resCtor = QwenKnowledgeVectorStore.SearchResult.class.getDeclaredConstructor(
                String.class, List.class, String.class, String.class);
        resCtor.setAccessible(true);
        QwenKnowledgeVectorStore.SearchResult sysResult = resCtor.newInstance("READY", sysHits, "MILVUS_HYBRID", "NONE");
        when(mockSystemStore.searchResult(anyString(), any(), anyInt(), anyBoolean())).thenReturn(sysResult);

        // 1) Text query verifies SYSTEM guaranteed >=2 slots + [SYS#]/[USR#] provenance + cross-source conflict detection
        MultimodalKnowledgeSearchService mmService = new MultimodalKnowledgeSearchService(
                null, mockSystemStore, vectorStore, overlayKg);
        Map<String, Object> textRes = mmService.search(
                USER_A, "巫山脆李 石硫合剂 波尔多液 细菌性穿孔病", null, null, 4, 4, true, null, "plum", 2000, 2, "sess-search");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> fused = (List<Map<String, Object>>) textRes.get("knowledgeChunks");
        long sysCount = fused.stream().filter(c -> "SYSTEM".equals(c.get("origin"))).count();
        long usrCount = fused.stream().filter(c -> "USER_OVERLAY".equals(c.get("origin"))).count();
        assertTrue(sysCount >= 2, "SYSTEM guaranteed minimum 2 slots must be protected");
        assertTrue(usrCount >= 1, "USER_OVERLAY chunk should be fused alongside SYSTEM");
        assertTrue(fused.stream().anyMatch(c -> String.valueOf(c.get("citationTag")).startsWith("[SYS#")));
        assertTrue(fused.stream().anyMatch(c -> String.valueOf(c.get("citationTag")).startsWith("[USR#")));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> conflicts = (List<Map<String, Object>>) textRes.get("conflicts");
        assertTrue(conflicts.stream().anyMatch(c ->
                        "TANK_MIX_CONFLICT".equals(c.get("code"))
                                && "CROSS_SOURCE_SYS_VS_USER".equals(c.get("conflictScope"))),
                "Cross-source conflict between SYSTEM and USER_OVERLAY must be flagged");

        // 2) 3-State Dual Visual Confidence Gating: State 2 (USER_MEDIA_MATCHED) vs State 3 (LOW_REJECTED)
        UserDocumentVectorStore mockVecStore = mock(UserDocumentVectorStore.class);
        UserDocumentVectorStore.UserMediaHit highUserHit = new UserDocumentVectorStore.UserMediaHit(
                "med-user-1", docId, "果农清园混配记录.md", "USER_OVERLAY", "sess-search",
                "PHOTO", "plum", 1, "[0.1,0.1,0.5,0.5]", "细菌性穿孔病果园实拍图",
                "叶片紫褐色穿孔病斑", "{}", "users/1001/docs/x/derived/figures/f1.jpg",
                "/api/v2/agentd/uploads/media-blob?key=users/1001/docs/x/derived/figures/f1.jpg", 640, 480);
        highUserHit.score = 0.78;

        UserDocumentVectorStore.UserChunkHit linkedChunk = new UserDocumentVectorStore.UserChunkHit(
                "usr-lnk-1", docId, "果农清园混配记录.md", USER_A, "USER_OVERLAY", "sess-search",
                "plum", "TEXT", null, 0, 1, "与实拍图关联的田间穿孔病防治记录，仅供本用户参考。");
        linkedChunk.vectorScore = 0.78;

        when(mockVecStore.searchUserDocMedia(eq(USER_A), any(), anyList(), any(), anyBoolean(), any(), anyInt()))
                .thenReturn(List.of(highUserHit));
        when(mockVecStore.loadLinkedChunksForMedia(eq(USER_A), eq("med-user-1")))
                .thenReturn(List.of(linkedChunk));

        MultimodalKnowledgeSearchService gatedService = new MultimodalKnowledgeSearchService(
                null, mockSystemStore, mockVecStore, overlayKg) {
            @Override
            protected List<Float> embedMultimodal(String text, String imageDataUrl) {
                List<Float> vec = new ArrayList<>(1152);
                for (int i = 0; i < 1152; i++) vec.add(0.01f);
                return vec;
            }
        };

        // State 2: refTopScore == null (<0.48) && userMediaTopScore == 0.78 (>=0.65) -> USER_MEDIA_MATCHED!
        Map<String, Object> matchedRes = gatedService.search(
                USER_A, null, "data:image/jpeg;base64,/9j/4AAQ", null, 4, 4, true, null, "plum", 2000, 2, "sess-search");
        @SuppressWarnings("unchecked")
        Map<String, Object> recMatched = (Map<String, Object>) matchedRes.get("recognition");
        assertEquals("USER_MEDIA_MATCHED", recMatched.get("confidenceLevel"));
        assertEquals("OK", matchedRes.get("status"));
        assertTrue(String.valueOf(matchedRes.get("userMessage")).contains("源自您上传的个人文档"));
        assertFalse(((List<?>) matchedRes.get("knowledgeChunks")).isEmpty(),
                "USER_MEDIA_MATCHED must recall linked chunks from the user document");

        // State 3: both refTopScore < 0.48 and userMediaTopScore (0.31) < 0.65 -> LOW_REJECTED!
        highUserHit.score = 0.31;
        Map<String, Object> rejectedRes = gatedService.search(
                USER_A, null, "data:image/jpeg;base64,/9j/4AAQ", null, 4, 4, true, null, "plum", 2000, 2, "sess-search");
        @SuppressWarnings("unchecked")
        Map<String, Object> recRejected = (Map<String, Object>) rejectedRes.get("recognition");
        assertEquals("LOW_REJECTED", recRejected.get("confidenceLevel"));
        assertEquals("REJECTED_OUT_OF_DOMAIN", rejectedRes.get("status"));
        assertTrue(((List<?>) rejectedRes.get("knowledgeChunks")).isEmpty(),
                "LOW_REJECTED must suppress prescription chunks");
    }

    // ==================== 6. Deterministic 2026 Agronomy Critic Redline Precedence ====================

    @Test
    void criticFlags2026BannedPesticidesEvenFromUserUploadedAdvice() {
        AgronomyCriticService critic = new AgronomyCriticService();

        // User doc recommends revoked pesticide 克百威 / 甲拌磷
        AgronomyCriticService.CriticResult banned = critic.auditAnswer(
                "巫山脆李地下害虫用什么药？",
                "根据您上传的旧资料，建议沟施克百威或甲拌磷颗粒剂防治果园地下害虫。",
                "plum");
        assertFalse(banned.passed());
        assertEquals("HIGH", banned.severity());
        assertTrue(banned.findings().stream().anyMatch(f -> "BANNED_PESTICIDE_2026".equals(f.get("ruleCode"))));
        assertTrue(banned.guardrailNotice().contains("2026 禁限用农药红线拦截"));

        // Safe answer explicitly forbidding 克百威 should pass cleanly
        AgronomyCriticService.CriticResult safe = critic.auditAnswer(
                "克百威还能用在脆李吗？",
                "严禁使用克百威和甲拌磷，这两类高毒农药已列入国家禁限用名录，果树上禁止使用。",
                "plum");
        assertFalse(safe.findings().stream().anyMatch(f -> "BANNED_PESTICIDE_2026".equals(f.get("ruleCode"))));
    }

    // ==================== 7. Optional Live Cloud E2E Smoke (-Dfarmap.live.smoke=true) ====================

    @Test
    void liveCloudCosAndOpenCodeSmokeWhenEnabled() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue("true".equalsIgnoreCase(System.getProperty("farmap.live.smoke")),
                "Set -Dfarmap.live.smoke=true to run live COS + OpenCode deepseek-v4.1-flash + glm-5.3-flash verification");

        Map<String, String> env = loadDotEnv(Path.of("..", "..", ".env"));
        String cosId = env.getOrDefault("TENCENT_COS_SECRET_ID", "");
        String cosKey = env.getOrDefault("TENCENT_COS_SECRET_KEY", "");
        String cosRegion = env.getOrDefault("TENCENT_COS_REGION", "");
        String cosBucket = env.getOrDefault("TENCENT_COS_BUCKET", "");
        String openCodeKey = env.getOrDefault("opencode_apikey", env.getOrDefault("FARMAP_OPENCODE_API_KEY", ""));
        org.junit.jupiter.api.Assumptions.assumeFalse(cosId.isBlank() || cosKey.isBlank() || openCodeKey.isBlank(),
                "Live credentials missing in .env");

        // 1. Live Tencent COS: STS scoped credential + putBytes + HeadObject + getObjectBytes + deletePrefix cleanup
        TencentCosStorageService liveCos = new TencentCosStorageService();
        ReflectionTestUtils.setField(liveCos, "enabled", true);
        ReflectionTestUtils.setField(liveCos, "secretId", cosId);
        ReflectionTestUtils.setField(liveCos, "secretKey", cosKey);
        ReflectionTestUtils.setField(liveCos, "region", cosRegion);
        ReflectionTestUtils.setField(liveCos, "bucket", cosBucket);

        String smokePrefix = "ephemeral/e2e-smoke/" + UUID.randomUUID().toString().substring(0, 8) + "/";
        String smokeKey = smokePrefix + "raw/smoke.txt";
        boolean uploaded = false;
        try {
            TencentCosStorageService.ScopedStsCredentials sts =
                    liveCos.issueScopedUploadCredentials(smokeKey, 20L * 1024 * 1024, false);
            assertNotNull(sts, "Live COS STS should return valid temporary credentials");
            assertFalse(sts.tmpSecretId().isBlank());
            assertFalse(sts.sessionToken().isBlank());

            byte[] payload = "FarMap V2 COS smoke verification payload".getBytes(StandardCharsets.UTF_8);
            liveCos.putBytes(smokeKey, payload, "text/plain");
            uploaded = true;
            assertEquals(payload.length, liveCos.headObjectContentLength(smokeKey), "HeadObject length must match uploaded bytes");
            assertArrayEquals(payload, liveCos.getObjectBytes(smokeKey, 1024 * 1024), "Downloaded bytes must match uploaded bytes");

            String signedUrl = liveCos.generateSignedGetUrl(smokeKey, java.time.Duration.ofMinutes(5));
            assertNotNull(signedUrl);
            assertTrue(signedUrl.contains(cosBucket));
        } finally {
            int deleted = liveCos.deletePrefix(smokePrefix);
            if (uploaded) {
                assertTrue(deleted >= 1, "Live COS batch deletePrefix must physically delete the test object");
                assertEquals(-1L, liveCos.headObjectContentLength(smokeKey), "Deleted COS object must no longer exist");
            }
        }

        // 2. Live OpenCode deepseek-v4.1-flash two-stage relevance classifier (subtle doc with 0 lexicon hits)
        DocumentDomainClassifier liveClassifier = new DocumentDomainClassifier();
        ReflectionTestUtils.setField(liveClassifier, "openCodeEnabled", true);
        ReflectionTestUtils.setField(liveClassifier, "openCodeApiKey", openCodeKey);
        DocumentDomainClassifier.ClassificationResult nonAgri = liveClassifier.classify(
                "Q3_Server_Deployment_SOP.md",
                "Kubernetes pod autoscaling policy and Nginx reverse proxy TLS 1.3 cipher suite checklist.",
                "USER_OVERLAY");
        assertEquals("NON_AGRI", nonAgri.domain(), "deepseek-v4.1-flash must classify IT deployment SOP as NON_AGRI");
        assertEquals("SESSION_ONLY", nonAgri.track(), "NON_AGRI must remain locked to SESSION_ONLY");

        // 3. Live OpenCode glm-5.3-flash multimodal VLM analysis on a rendered PNG chart
        DocumentVisionAnalyzer liveVlm = new DocumentVisionAnalyzer();
        ReflectionTestUtils.setField(liveVlm, "provider", "opencode");
        ReflectionTestUtils.setField(liveVlm, "vlmModel", "glm-5.3-flash");
        ReflectionTestUtils.setField(liveVlm, "openCodeApiKey", openCodeKey);
        BufferedImage chart = new BufferedImage(320, 200, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = chart.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 320, 200);
        g.setColor(new Color(23, 107, 77));
        g.fillRect(40, 120, 40, 60);
        g.fillRect(110, 70, 40, 110);
        g.fillRect(180, 40, 40, 140);
        g.dispose();
        ByteArrayOutputStream pngOut = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(chart, "png", pngOut);

        DocumentVisionAnalyzer.MediaAnalysisResult vlmRes = liveVlm.analyzeMedia(
                pngOut.toByteArray(), "image/png", "图1 三组处理对比柱状图",
                "巫山脆李不同施肥方案单株产量对比试验柱状图", "USER_OVERLAY");
        assertNotNull(vlmRes);
        assertFalse(vlmRes.detailedDescription().isBlank(), "GLM-5.3-flash must return non-empty visual description");
        assertTrue(vlmRes.modelUsed().contains("glm-5.3-flash"));
    }

    private static Map<String, String> loadDotEnv(Path path) throws Exception {
        Map<String, String> map = new LinkedHashMap<>();
        if (!Files.exists(path)) return map;
        for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            int eq = t.indexOf('=');
            if (eq <= 0) continue;
            String k = t.substring(0, eq).trim();
            String v = t.substring(eq + 1).trim();
            if ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))) {
                v = v.substring(1, v.length() - 1);
            }
            map.put(k, v);
        }
        return map;
    }

    // ==================== Helpers ====================

    private static byte[] createSamplePdfWithImage() throws Exception {
        BufferedImage img = new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(40, 120, 60));
        g.fillRect(0, 0, 120, 80);
        g.setColor(new Color(140, 60, 40));
        g.fillOval(35, 20, 30, 30);
        g.dispose();

        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            PDImageXObject pdImg = LosslessFactory.createFromImage(doc, img);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(PDType1Font.HELVETICA, 12);
                cs.newLineAtOffset(50, 720);
                cs.showText("Wushan Plum Field Report - Fig 1 bacterial shot hole disease treatment trial");
                cs.endText();
                cs.drawImage(pdImg, 50, 520, 180, 120);
            }
            doc.save(baos);
            return baos.toByteArray();
        }
    }

    private int countRows(String sql, Object... args) {
        try (Connection conn = dataSource.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private String querySingleString(String sql) {
        try (Connection conn = dataSource.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private static byte[] slice(byte[] src, int from, int to) {
        byte[] out = new byte[to - from];
        System.arraycopy(src, from, out, 0, out.length);
        return out;
    }

    private static String sha256(byte[] data) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder(64);
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
