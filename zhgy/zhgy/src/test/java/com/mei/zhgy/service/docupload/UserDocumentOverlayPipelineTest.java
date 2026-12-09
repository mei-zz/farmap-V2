package com.mei.zhgy.service.docupload;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mei.zhgy.context.BaseContext;
import com.mei.zhgy.controller.UserDocumentUploadController;
import com.mei.zhgy.service.agent.AgronomyCriticService;
import com.mei.zhgy.service.agent.pi.PiAgentRuntime;
import com.mei.zhgy.service.copilot.AgriculturalToolRegistry;
import com.mei.zhgy.service.copilot.CopilotConversationSnapshot;
import com.mei.zhgy.service.copilot.JdbcCopilotConversationRepository;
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
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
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
        assertEquals("SESSION_READY", done.get("status"), "Pure-text SESSION_ONLY doc must finalize directly in SESSION_READY");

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

    // ==================== 6b. QA Optimization Regression Suite (B-P0-1..3, B-P1-1..6, B-P2-1..2) ====================

    @Test
    void legacyCopilotSchemaAutoMigratesMissingCustomTitleAndPinned() throws Exception {
        // [B-P0-1] Simulate historical DB restore missing custom_title & pinned on copilot_conversations
        try (Connection conn = dataSource.getConnection(); Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE copilot_conversations (
                        conversation_id VARCHAR(96) PRIMARY KEY,
                        user_id BIGINT NOT NULL,
                        status VARCHAR(16) NOT NULL,
                        active_farm_id VARCHAR(128),
                        active_field_id VARCHAR(128),
                        active_diagnosis_id VARCHAR(128),
                        active_recommendation_id VARCHAR(128),
                        active_run_id VARCHAR(128),
                        active_action_id VARCHAR(128),
                        active_task_id VARCHAR(128),
                        active_outcome_id VARCHAR(128),
                        last_intent VARCHAR(64),
                        summary_json CLOB,
                        summary_version INT NOT NULL DEFAULT 0,
                        turn_count INT NOT NULL DEFAULT 0,
                        version BIGINT NOT NULL DEFAULT 0,
                        pending_type VARCHAR(64),
                        pending_question CLOB,
                        pending_created_turn INT,
                        pending_expires_after_turn INT,
                        created_at TIMESTAMP NULL,
                        updated_at TIMESTAMP NULL,
                        expires_at TIMESTAMP NULL
                    )
                    """);
            st.execute("""
                    CREATE TABLE copilot_turns (
                        turn_id VARCHAR(96) PRIMARY KEY,
                        conversation_id VARCHAR(96) NOT NULL,
                        user_id BIGINT NOT NULL,
                        role VARCHAR(20) NOT NULL,
                        message CLOB NOT NULL,
                        intent VARCHAR(64),
                        trace_id VARCHAR(96),
                        client_message_id VARCHAR(160),
                        result_json CLOB,
                        created_at TIMESTAMP NULL
                    )
                    """);
        }
        JdbcCopilotConversationRepository repo = new JdbcCopilotConversationRepository(new JdbcTemplate(dataSource));
        repo.ensureTable();

        CopilotConversationSnapshot snap = CopilotConversationSnapshot.builder()
                .conversationId("conv-legacy-1")
                .userId(USER_A)
                .status("ACTIVE")
                .turnCount(0)
                .version(0L)
                .summaryVersion(0)
                .createdAt(java.time.Instant.now())
                .updatedAt(java.time.Instant.now())
                .expiresAt(java.time.Instant.now().plus(java.time.Duration.ofDays(30)))
                .build();
        repo.create(snap);
        assertTrue(repo.rename("conv-legacy-1", USER_A, "历史迁移会话"));
        assertTrue(repo.setPinned("conv-legacy-1", USER_A, true));

        List<CopilotConversationSnapshot> list = repo.list(USER_A, 10);
        assertEquals(1, list.size());
        assertEquals("历史迁移会话", list.get(0).getCustomTitle());
        assertTrue(list.get(0).isPinned());
    }

    @Test
    void localMediaBlobSignedUrlEnforcesAuthAndControllerMapsUserDocNotFoundTo404() throws Exception {
        // [B-P0-2] Short-lived HMAC signed local media-blob URL works without JWT and blocks tamper/expiry/cross-user
        String key = "users/" + USER_A + "/docs/doc-signed/derived/figures/fig1.jpg";
        byte[] jpegPayload = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10};
        cosStorage.putBytes(key, jpegPayload, "image/jpeg");

        String signedUrl = cosStorage.generateSignedGetUrl(key, java.time.Duration.ofMinutes(10));
        assertNotNull(signedUrl);
        assertTrue(signedUrl.contains("/api/v2/agentd/uploads/media-blob?key="));
        assertTrue(signedUrl.contains("&uid=" + USER_A));
        assertTrue(signedUrl.contains("&exp="));
        assertTrue(signedUrl.contains("&sig="));

        Map<String, String> params = parseQueryParams(signedUrl);
        long exp = Long.parseLong(params.get("exp"));
        String sig = params.get("sig");

        BaseContext.removeCurrentId();
        UserDocumentUploadController controller = new UserDocumentUploadController(ingestionService, sseHub, cosStorage);
        ResponseEntity<byte[]> ok = controller.readLocalMediaBlob(key, USER_A, exp, sig);
        assertEquals(200, ok.getStatusCode().value());
        assertArrayEquals(jpegPayload, ok.getBody());
        assertEquals("image/jpeg", ok.getHeaders().getFirst("Content-Type"));

        // Tampered signature -> 403
        assertEquals(403, controller.readLocalMediaBlob(key, USER_A, exp, "000000tampered").getStatusCode().value());
        // Expired timestamp -> 403
        assertEquals(403, controller.readLocalMediaBlob(key, USER_A, 1000L, sig).getStatusCode().value());
        // Cross-user uid -> 403
        assertEquals(403, controller.readLocalMediaBlob(key, USER_B, exp, sig).getStatusCode().value());

        // [B-P0-3] USER_DOC_NOT_FOUND maps cleanly to HTTP 404 (not 500)
        ResponseEntity<Map<String, Object>> err404 = controller.handleKnowledgeError(
                new KnowledgeBackendException("USER_DOC_NOT_FOUND", "文档不存在或无权访问"));
        assertEquals(404, err404.getStatusCode().value());
    }

    @Test
    void pdfTableExtractionFourWayMediaTaxonomyAndCaptionBindingWorkAccurately() throws Exception {
        // [B-P1-1] & [B-P1-2] Positioned PDF table + embedded chart image with clear caption
        byte[] pdfBytes = createSamplePdfWithTableAndChart();
        DocumentLayoutExtractor.DeepLayoutResult deep = layoutExtractor.extractDeepLayout(
                "wushan_rainfall_table_chart.pdf", pdfBytes, 12);

        boolean hasTable = deep.tables().stream().anyMatch(t ->
                t.markdown() != null && t.markdown().contains("|") && t.markdown().contains("Difenoconazole"));
        assertTrue(hasTable, "PDF coordinate-clustered table should be extracted with Markdown rows");

        assertFalse(deep.visuals().isEmpty(), "Embedded PDF chart image should be extracted");
        var figureUnit = deep.visuals().get(0);
        assertNotNull(figureUnit.caption());
        assertTrue(figureUnit.caption().contains("Fig 2") || figureUnit.caption().contains("cracking"),
                "Figure caption should capture full descriptive caption instead of table title, got: " + figureUnit.caption());
        assertFalse(figureUnit.caption().startsWith("Table 1"),
                "Figure caption must NOT wrongly capture table title");

        // Verify offline 4-way visual type classifier distinguishes CHART / DIAGRAM / PHOTO without duplicate filename
        DocumentVisionAnalyzer offlineVlm = new DocumentVisionAnalyzer();
        ReflectionTestUtils.setField(offlineVlm, "openCodeApiKey", "");
        var chartRes = offlineVlm.analyzeMedia(
                new byte[]{1, 2, 3}, "image/png", "图2 降雨量与裂果率折线图", "2026巫山脆李裂果统计折线图", "USER_OVERLAY");
        assertEquals("CHART", chartRes.mediaType());
        var diagramRes = offlineVlm.analyzeMedia(
                new byte[]{1, 2, 3}, "image/png", "图3 农事作业流程图", "清园到采收管理流程示意图", "USER_OVERLAY");
        assertEquals("DIAGRAM", diagramRes.mediaType());
    }

    @Test
    void scannedPdfEmptyOcrTransitionsToOcrDegradedAndSupportsRetry() throws Exception {
        // [B-P1-3] Scanned PDF (image-only, 0 text) with empty OCR must enter OCR_DEGRADED, never silent OVERLAY_INDEXED
        byte[] scannedPdf = createScannedImageOnlyPdf();
        when(visionAnalyzer.ocrPage(any(), anyString(), anyInt())).thenReturn("");

        Map<String, Object> init = ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                "巫山脆李扫描农事手稿.pdf", scannedPdf.length, "application/pdf", null, "sess-scan", "AUTO"));
        String docId = String.valueOf(init.get("docId"));
        ingestionService.uploadSingleDirectRelay(USER_A, docId, scannedPdf);
        ingestionService.completeUpload(USER_A, docId,
                new UserDocumentIngestionService.CompleteUploadRequest("AUTO", false, null));

        outboxWorker.drainPendingSynchronously();
        Map<String, Object> degraded = ingestionService.getDocumentDetail(USER_A, docId);
        assertEquals("OCR_DEGRADED", degraded.get("status"),
                "Scanned PDF with <15 OCR chars must transition to OCR_DEGRADED");

        // Now simulate OCR recovery and trigger retryOcr
        when(visionAnalyzer.ocrPage(any(), anyString(), anyInt()))
                .thenReturn("巫山脆李褐腐病防治方案：硬核期喷施10%苯醚甲环唑1500倍液，严格遵守采前21天安全间隔期。");
        Map<String, Object> retried = ingestionService.retryOcr(USER_A, docId);
        assertEquals("OCR_PROCESSING", retried.get("status"));

        outboxWorker.drainPendingSynchronously();
        Map<String, Object> recovered = ingestionService.getDocumentDetail(USER_A, docId);
        assertEquals("OVERLAY_INDEXED", recovered.get("status"),
                "Retried scanned PDF with valid OCR text should progress to OVERLAY_INDEXED");
        assertTrue(((Number) recovered.get("chunkCount")).intValue() >= 1);
    }

    @Test
    void englishPlumDocClassifiesOfflineAndSessionPdfWithImageEndsInSessionMediaReady() throws Exception {
        // [B-P1-5] English plum document matches Stage-1 English agronomy lexicon offline
        DocumentDomainClassifier.ClassificationResult enPlum = domainClassifier.classify(
                "Wushan_Crisp_Plum_Monilinia_Management_2026.pdf",
                "Prunus salicina orchard brown rot control using difenoconazole and tebuconazole fungicide with 21-day pre-harvest interval.",
                "AUTO");
        assertEquals("AGRI_RELEVANT", enPlum.domain());
        assertEquals("plum", enPlum.cropScope());
        assertEquals("USER_OVERLAY", enPlum.track());

        // [B-P1-4] Non-agri PDF WITH an image must end in SESSION_MEDIA_READY (zero _KG_ in status, zero KG rows)
        byte[] nonAgriPdf = createNonAgriPdfWithImage();
        Map<String, Object> init = ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                "Q4_Office_Budget_Report.pdf", nonAgriPdf.length, "application/pdf", null, "sess-nonagri-img", "AUTO"));
        String docId = String.valueOf(init.get("docId"));
        ingestionService.uploadSingleDirectRelay(USER_A, docId, nonAgriPdf);
        ingestionService.completeUpload(USER_A, docId,
                new UserDocumentIngestionService.CompleteUploadRequest("AUTO", false, null));
        outboxWorker.drainPendingSynchronously();

        Map<String, Object> detail = ingestionService.getDocumentDetail(USER_A, docId);
        assertEquals("SESSION_ONLY", detail.get("track"));
        assertEquals("SESSION_MEDIA_READY", detail.get("status"),
                "Non-agri visual doc must terminate in SESSION_MEDIA_READY without _KG_ naming");
        assertFalse(String.valueOf(detail.get("status")).contains("KG"));
        assertEquals(0, countRows("SELECT COUNT(*) FROM kg_entities WHERE owner_user_id = ?", USER_A));
    }

    @Test
    void lexicalRecallSurvivesLargeDistractionDocAndPopulatesReverseUserDocMedia() throws Exception {
        // [B-P1-6] Upload small plum PDF with image + target pesticide & rainfall terms
        byte[] pdfBytes = createSamplePdfWithImage();
        Map<String, Object> initPdf = ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                "巫山脆李褐腐病与裂果试验.pdf", pdfBytes.length, "application/pdf", null, "sess-lex", "AUTO"));
        String pdfDocId = String.valueOf(initPdf.get("docId"));
        ingestionService.uploadSingleDirectRelay(USER_A, pdfDocId, pdfBytes);
        ingestionService.completeUpload(USER_A, pdfDocId,
                new UserDocumentIngestionService.CompleteUploadRequest("AUTO", false, null));
        outboxWorker.drainPendingSynchronously();

        // Insert a targeted chunk on the PDF doc + 460 newer distraction chunks from another doc (> old 400-row cap)
        String dummySha = "0".repeat(64);
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO user_doc_chunks (chunk_id, doc_id, owner_user_id, scope, session_id, crop_scope, unit_type, chunk_index, page_num, content, content_hash, is_fast_lane, created_at) "
                            + "VALUES (?, ?, ?, 'USER_OVERLAY', 'sess-lex', 'plum', 'TEXT', 99, 1, ?, ?, FALSE, CURRENT_TIMESTAMP)")) {
                ps.setString(1, "chk-target-plum");
                ps.setString(2, pdfDocId);
                ps.setLong(3, USER_A);
                ps.setString(4, "硬核期褐腐病防治推荐10%苯醚甲环唑1500倍液或43%戊唑醇3000倍液，采前安全间隔期PHI为21天；5月降雨量128mm时裂果率18.6%折线图峰值明显。");
                ps.setString(5, dummySha);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO user_documents (doc_id, owner_user_id, session_id, file_name, content_type, file_size, sha256, track, crop_scope, cos_prefix, cos_raw_key, status, created_at, updated_at) "
                            + "VALUES ('doc-distract', ?, 'sess-lex', 'large_log.txt', 'text/plain', 500000, ?, 'USER_OVERLAY', 'plum', 'users/1001/docs/doc-distract/', 'users/1001/docs/doc-distract/raw/large_log.txt', 'OVERLAY_INDEXED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)")) {
                ps.setLong(1, USER_A);
                ps.setString(2, dummySha);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO user_doc_chunks (chunk_id, doc_id, owner_user_id, scope, session_id, crop_scope, unit_type, chunk_index, page_num, content, content_hash, is_fast_lane, created_at) "
                            + "VALUES (?, 'doc-distract', ?, 'USER_OVERLAY', 'sess-lex', 'plum', 'TEXT', ?, 1, ?, ?, FALSE, CURRENT_TIMESTAMP)")) {
                for (int i = 0; i < 460; i++) {
                    ps.setString(1, "chk-dist-" + i);
                    ps.setLong(2, USER_A);
                    ps.setInt(3, i);
                    ps.setString(4, "普通果园日常巡查记录编号" + i + "：今日天气晴朗，果树长势平稳，无特殊病斑发生。");
                    ps.setString(5, dummySha);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }

        QwenKnowledgeVectorStore mockSys = mock(QwenKnowledgeVectorStore.class);
        when(mockSys.isProductionEnabled()).thenReturn(false);
        MultimodalKnowledgeSearchService mm = new MultimodalKnowledgeSearchService(null, mockSys, vectorStore, overlayKg);

        Map<String, Object> res1 = mm.search(
                USER_A, "苯醚甲环唑 1500倍液 戊唑醇 3000倍液 PHI", null, "ALL", 6, 6, true, null, "plum", 2000, 2, "sess-lex");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> chunks1 = (List<Map<String, Object>>) res1.get("knowledgeChunks");
        assertTrue(chunks1.stream().anyMatch(c -> String.valueOf(c.get("content")).contains("苯醚甲环唑")),
                "Older PDF chunk must survive 460 newer distraction chunks via SQL LIKE pre-fetch");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> userDocMedia = (List<Map<String, Object>>) res1.get("userDocMedia");
        assertFalse(userDocMedia.isEmpty(),
                "Reverse chunk->media attachment must populate userDocMedia even in lexical degraded mode");
        assertNotNull(userDocMedia.get(0).get("imageUrl"));
    }

    @Test
    void inspectDocumentMediaEnforcesPerTurnBudgetOfThree() throws Exception {
        // [B-P2-2] Per-turn budget guardrail stops 4th inspect_document_media call with BUDGET_EXCEEDED
        var factory = AgriculturalToolRegistry.class.getDeclaredMethod(
                "inspectDocumentMediaTool", UserDocumentIngestionService.class, Long.class, String.class);
        factory.setAccessible(true);
        UserDocumentIngestionService mockDocs = mock(UserDocumentIngestionService.class);
        when(mockDocs.inspectMediaUnit(eq(USER_A), eq("sess-budget"), anyString(), anyString()))
                .thenReturn(Map.of("status", "READY", "visualAnswer", "ok"));
        PiAgentRuntime.ReadTool tool =
                (PiAgentRuntime.ReadTool) factory.invoke(null, mockDocs, USER_A, "sess-budget");

        var args = new ObjectMapper().valueToTree(Map.of(
                "mediaId", "med-1",
                "visualQuestion", "红色虚线数值是多少？"
        ));
        for (int i = 1; i <= 3; i++) {
            var reply = tool.execute().apply(args);
            assertEquals("READY", ((Map<?, ?>) reply.data()).get("status"));
        }
        var fourth = tool.execute().apply(args);
        assertEquals("BUDGET_EXCEEDED", ((Map<?, ?>) fourth.data()).get("status"));
        verify(mockDocs, times(3)).inspectMediaUnit(eq(USER_A), eq("sess-budget"), eq("med-1"), anyString());
    }

    // ==================== 6c. V2 Field-Test Follow-up Regression Suite (N1-N6) ====================

    @Test
    void n1EntitySummaryDocCountMatchesLinkedOverlayMedia() throws Exception {
        // [N1] SYSTEM entity with 0 text-chunk attributions but 2 linked user media units from 1 doc
        // must report "1 篇个人文档" in BOTH summary and metadata.overlayDocumentCount (never "0 篇").
        String dummySha = "1".repeat(64);
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO user_documents (doc_id, owner_user_id, session_id, file_name, content_type, file_size, sha256, track, crop_scope, cos_prefix, cos_raw_key, status, created_at, updated_at) "
                            + "VALUES ('doc-n1', ?, 'sess-n1', '脆李穿孔病图集.pdf', 'application/pdf', 12345, ?, 'USER_OVERLAY', 'plum', 'users/1001/docs/doc-n1/', 'users/1001/docs/doc-n1/raw/a.pdf', 'OVERLAY_INDEXED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)")) {
                ps.setLong(1, USER_A);
                ps.setString(2, dummySha);
                ps.executeUpdate();
            }
            for (int i = 1; i <= 2; i++) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO doc_media_units (media_id, doc_id, owner_user_id, scope, session_id, crop_scope, media_type, page_num, caption_text, detailed_description, cos_key, created_at) "
                                + "VALUES (?, 'doc-n1', ?, 'USER_OVERLAY', 'sess-n1', 'plum', 'PHOTO', ?, ?, '病叶特写', 'users/1001/docs/doc-n1/derived/m.jpg', CURRENT_TIMESTAMP)")) {
                    ps.setString(1, "med-n1-" + i);
                    ps.setLong(2, USER_A);
                    ps.setInt(3, i);
                    ps.setString(4, "图" + i + " 褐腐病实拍");
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO kg_entity_media_links (link_id, owner_user_id, scope, entity_id, doc_id, media_id, relation_note, created_at) "
                                + "VALUES (?, ?, 'USER_OVERLAY', 'onto-dis-brown-rot', 'doc-n1', ?, '图注关联', CURRENT_TIMESTAMP)")) {
                    ps.setString(1, "em-n1-" + i);
                    ps.setLong(2, USER_A);
                    ps.setString(3, "med-n1-" + i);
                    ps.executeUpdate();
                }
            }
        }
        Map<String, Object> graph = ontologyGraphService.buildOntologyGraph(null, USER_A);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) graph.get("nodes");
        Map<String, Object> brownRot = nodes.stream()
                .filter(n -> "onto-dis-brown-rot".equals(n.get("id")))
                .findFirst()
                .orElseThrow();
        assertFalse(String.valueOf(brownRot.get("summary")).contains("0 篇个人文档"),
                "Summary must NEVER say 0 docs when media links exist: " + brownRot.get("summary"));
        assertTrue(String.valueOf(brownRot.get("summary")).contains("1 篇个人文档"));
        @SuppressWarnings("unchecked")
        Map<String, Object> meta = (Map<String, Object>) brownRot.get("metadata");
        assertEquals(1, meta.get("overlayDocumentCount"));
        assertTrue(((List<?>) meta.get("overlaySourceDocuments")).contains("脆李穿孔病图集.pdf"));
    }

    @Test
    void n2PdfNullGlyphSanitizationAndCorruptionDetectionWorkAccurately() {
        // [N2] Control-char cleaning + subset-font missing-digit detection
        assertTrue(DocumentLayoutExtractor.hasCorruptedFontGlyphs("苯醚甲环唑\u0000\u0000\u0000\u0000倍液，安全间隔期\u0000\u0000天"));
        assertTrue(DocumentLayoutExtractor.hasCorruptedFontGlyphs("| 物候期 | 苯醚甲环唑 | 倍液 | 天 |"));
        assertFalse(DocumentLayoutExtractor.hasCorruptedFontGlyphs("10%苯醚甲环唑1500倍液，采前安全间隔期14天"));
        assertEquals("图1：1500倍液", DocumentLayoutExtractor.sanitizeControlChars("图\u00001：\u0001\u00071500倍液\uFFFD"));
    }

    @Test
    void n3SideBySidePdfCaptionsPairBy2DXCenterAndDecoupleTableText() throws Exception {
        // [N3] Two side-by-side images sharing the exact same Y caption row must NOT merge captions or misclassify photo as CHART
        byte[] pdfBytes = createSideBySideTwoFigurePdf();
        DocumentLayoutExtractor.DeepLayoutResult deep = layoutExtractor.extractDeepLayout(
                "wushan_multimodal_guide.pdf", pdfBytes, 12);
        assertEquals(2, deep.visuals().size(), "Both side-by-side images should be extracted");

        DocumentVisionAnalyzer offlineVlm = new DocumentVisionAnalyzer();
        ReflectionTestUtils.setField(offlineVlm, "openCodeApiKey", "");

        var leftVis = deep.visuals().stream().filter(v -> v.bbox()[0] < 0.35).findFirst().orElseThrow();
        var rightVis = deep.visuals().stream().filter(v -> v.bbox()[0] >= 0.35).findFirst().orElseThrow();

        assertTrue(leftVis.caption().contains("line chart") || leftVis.caption().contains("rainfall"),
                "Left chart should bind to left caption, got: " + leftVis.caption());
        assertFalse(leftVis.caption().contains("lesion photo"),
                "Left caption must NOT merge right caption: " + leftVis.caption());

        assertTrue(rightVis.caption().contains("lesion photo") || rightVis.caption().contains("leaf"),
                "Right photo should bind to right caption, got: " + rightVis.caption());
        assertFalse(rightVis.caption().contains("line chart"),
                "Right photo caption must NOT merge left chart caption: " + rightVis.caption());

        // Table rows must NOT leak into either image's surrounding context
        assertFalse(leftVis.surroundingText().contains("Difenoconazole"),
                "Table row leaked into left image context: " + leftVis.surroundingText());
        assertFalse(rightVis.surroundingText().contains("Difenoconazole"),
                "Table row leaked into right image context: " + rightVis.surroundingText());

        var leftVlm = offlineVlm.analyzeMedia(leftVis.jpegBytes(), "image/jpeg", leftVis.caption(), leftVis.surroundingText(), "USER_OVERLAY");
        var rightVlm = offlineVlm.analyzeMedia(rightVis.jpegBytes(), "image/jpeg", rightVis.caption(), rightVis.surroundingText(), "USER_OVERLAY");
        assertEquals("CHART", leftVlm.mediaType(), "Left rainfall trend visual must classify as CHART");
        assertEquals("PHOTO", rightVlm.mediaType(), "Right leaf lesion photo must classify as PHOTO, NOT CHART");
    }

    @Test
    void n5StandaloneImageTokenizationVlmPromotionAndPptxChartRecognition() throws Exception {
        // [N5 Part A1] Underscore filename tokenization matches English plum disease immediately
        var enPhoto = domainClassifier.classify("photo_brown_rot_leaf.png", "", "AUTO");
        assertEquals("AGRI_RELEVANT", enPhoto.domain());
        assertEquals("plum", enPhoto.cropScope());
        assertEquals("USER_OVERLAY", enPhoto.track());

        // [N5 Part A2] Generic-named standalone photo initially enters SESSION_ONLY, then promotes to USER_OVERLAY after VLM
        BufferedImage leafImg = new BufferedImage(160, 120, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = leafImg.createGraphics();
        g.setColor(new Color(45, 130, 55));
        g.fillRect(0, 0, 160, 120);
        g.dispose();
        ByteArrayOutputStream pngOut = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(leafImg, "png", pngOut);
        byte[] pngBytes = pngOut.toByteArray();

        when(visionAnalyzer.ocrPage(any(), anyString(), anyInt())).thenReturn("");
        Map<String, Object> init = ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                "IMG_20260512.png", pngBytes.length, "image/png", null, "sess-photo", "AUTO"));
        String photoDocId = String.valueOf(init.get("docId"));
        ingestionService.uploadSingleDirectRelay(USER_A, photoDocId, pngBytes);
        Map<String, Object> fastDone = ingestionService.completeUpload(USER_A, photoDocId,
                new UserDocumentIngestionService.CompleteUploadRequest("AUTO", false, null));
        assertEquals("OCR_PROCESSING", fastDone.get("status"));

        outboxWorker.drainPendingSynchronously();
        Map<String, Object> promoted = ingestionService.getDocumentDetail(USER_A, photoDocId);
        assertEquals("USER_OVERLAY", promoted.get("track"),
                "Standalone agricultural photo must auto-promote to USER_OVERLAY after VLM analysis");
        assertEquals("OVERLAY_INDEXED", promoted.get("status"));
        assertTrue(String.valueOf(promoted.get("cosPrefix")).startsWith("users/" + USER_A + "/docs/"),
                "Promoted photo COS prefix must relocate from ephemeral/ to users/");
        assertFalse(Files.exists(tempDir.resolve("cos-fallback").resolve("ephemeral").resolve(String.valueOf(USER_A)).resolve("sess-photo")),
                "Empty ephemeral parent directories must be pruned after promotion");

        // [N5 Part B] PPTX slide with "表1：" title + chart textbox + embedded chart PNG classifies as CHART
        byte[] pptxBytes = createSamplePptxWithTableTitleAndChart();
        DocumentLayoutExtractor.DeepLayoutResult pptxDeep = layoutExtractor.extractDeepLayout(
                "plum_training_deck.pptx", pptxBytes, 12);
        assertEquals(1, pptxDeep.visuals().size());
        var pptxVis = pptxDeep.visuals().get(0);
        assertTrue(pptxVis.caption().contains("折线图") || pptxVis.caption().contains("图2"),
                "PPTX caption should match non-table chart textbox, got: " + pptxVis.caption());
        DocumentVisionAnalyzer offlineVlm = new DocumentVisionAnalyzer();
        ReflectionTestUtils.setField(offlineVlm, "openCodeApiKey", "");
        var pptxVlm = offlineVlm.analyzeMedia(pptxVis.jpegBytes(), "image/jpeg", pptxVis.caption(), pptxVis.surroundingText(), "USER_OVERLAY");
        assertEquals("CHART", pptxVlm.mediaType(), "PPTX embedded chart must classify as CHART");
    }

    @Test
    void n6DeletedDocGetDetailReturns404AndPrunesEmptyLocalDirs() throws Exception {
        // [N6] Deleted document GET /{docId} returns USER_DOC_NOT_FOUND (404) & empty ephemeral/user dirs are pruned
        byte[] mdBytes = "# 巫山脆李褐腐病采前防控要点\n采前21天停药，推荐使用10%苯醚甲环唑1500倍液。".getBytes(StandardCharsets.UTF_8);
        Map<String, Object> init = ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                "plum_delete_check.md", mdBytes.length, "text/markdown", null, "sess-n6", "AUTO"));
        String docId = String.valueOf(init.get("docId"));
        ingestionService.uploadSingleDirectRelay(USER_A, docId, mdBytes);
        ingestionService.completeUpload(USER_A, docId,
                new UserDocumentIngestionService.CompleteUploadRequest("AUTO", false, null));

        // After Fast-Lane promotion from ephemeral/ -> users/, old empty ephemeral dir must be pruned
        assertFalse(Files.exists(tempDir.resolve("cos-fallback").resolve("ephemeral").resolve(String.valueOf(USER_A)).resolve("sess-n6")),
                "Empty ephemeral session dir must be pruned after Fast-Lane promotion");

        ingestionService.deleteDocument(USER_A, docId);
        // After delete, empty users/{uid}/docs/{docId} & users/{uid} dirs must be pruned too
        assertFalse(Files.exists(tempDir.resolve("cos-fallback").resolve("users").resolve(String.valueOf(USER_A)).resolve("docs").resolve(docId)));

        // Subsequent GET detail must throw USER_DOC_NOT_FOUND (-> HTTP 404), NOT return 200 status=DELETED
        KnowledgeBackendException notFound = assertThrows(KnowledgeBackendException.class,
                () -> ingestionService.getDocumentDetail(USER_A, docId));
        assertEquals("USER_DOC_NOT_FOUND", notFound.getCode());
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

    @Test
    void duplicateUploadAndForcedReindexNeverDoubleMediaUnitsOrChunks() throws Exception {
        byte[] pdfBytes = createSamplePdfWithTableAndChart();
        String sha256;
        {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(pdfBytes);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : d) sb.append(String.format("%02x", b));
            sha256 = sb.toString();
        }

        // 1. First upload + deep ingest -> OVERLAY_INDEXED
        Map<String, Object> init1 = ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                "05_climate_water_guidebook.pdf", pdfBytes.length, "application/pdf", sha256, "sess-idem-1", "AUTO"));
        assertEquals(false, init1.get("instantHit"));
        String docId = String.valueOf(init1.get("docId"));
        ingestionService.uploadSingleDirectRelay(USER_A, docId, pdfBytes);
        ingestionService.completeUpload(USER_A, docId,
                new UserDocumentIngestionService.CompleteUploadRequest("AUTO", false, null));
        outboxWorker.drainPendingSynchronously();

        Map<String, Object> detail1 = ingestionService.getDocumentDetail(USER_A, docId);
        assertEquals("OVERLAY_INDEXED", detail1.get("status"));
        int initialMediaCount = countRows("SELECT COUNT(*) FROM doc_media_units WHERE doc_id = ? AND owner_user_id = ?", docId, USER_A);
        int initialChunkCount = countRows("SELECT COUNT(*) FROM user_doc_chunks WHERE doc_id = ? AND owner_user_id = ?", docId, USER_A);
        assertTrue(initialMediaCount >= 1, "Initial deep ingest must produce visual/table media units");
        assertEquals(initialMediaCount, ((Number) detail1.get("mediaCount")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> firstMediaList = (List<Map<String, Object>>) detail1.get("mediaUnits");
        List<String> firstMediaIds = firstMediaList.stream().map(m -> String.valueOf(m.get("mediaId"))).toList();
        List<String> firstCosKeys = firstMediaList.stream()
                .map(m -> m.get("cosKey") == null ? "" : String.valueOf(m.get("cosKey")))
                .filter(k -> !k.isBlank())
                .toList();

        // 2. Duplicate SHA-256 upload -> instantHit reuses docId; even replaying /complete or duplicate outbox skips cleanly!
        Map<String, Object> init2 = ingestionService.initUpload(USER_A, new UserDocumentIngestionService.InitUploadRequest(
                "05_climate_water_guidebook.pdf", pdfBytes.length, "application/pdf", sha256, "sess-idem-2", "AUTO"));
        assertEquals(true, init2.get("instantHit"));
        assertEquals(docId, init2.get("docId"));

        Map<String, Object> replayComplete = ingestionService.completeUpload(USER_A, docId,
                new UserDocumentIngestionService.CompleteUploadRequest("AUTO", false, null));
        assertEquals(true, replayComplete.get("idempotentReplay"));
        assertEquals(false, replayComplete.get("asyncDeepQueued"));

        // Manually inject a duplicate non-forced ENQUEUE_DEEP_INGEST outbox event -> worker MUST skip!
        outboxWorker.handleEvent(new UserDocumentOutboxWorker.OutboxEvent(
                "evt-dup-skip", docId, USER_A, "ENQUEUE_DEEP_INGEST",
                "{\"docId\":\"" + docId + "\",\"ownerUserId\":" + USER_A + ",\"sha256\":\"" + sha256 + "\"}",
                60, 0));
        assertEquals(initialMediaCount,
                countRows("SELECT COUNT(*) FROM doc_media_units WHERE doc_id = ? AND owner_user_id = ?", docId, USER_A),
                "Duplicate deep ingest for already OVERLAY_INDEXED doc must NOT double doc_media_units");
        assertEquals(initialChunkCount,
                countRows("SELECT COUNT(*) FROM user_doc_chunks WHERE doc_id = ? AND owner_user_id = ?", docId, USER_A));

        // 3. Explicit forced re-index -> MUST wipe old media_units/chunks/links/derived blobs before inserting fresh batch!
        outboxWorker.handleEvent(new UserDocumentOutboxWorker.OutboxEvent(
                "evt-force-reindex", docId, USER_A, "ENQUEUE_DEEP_INGEST",
                "{\"docId\":\"" + docId + "\",\"ownerUserId\":" + USER_A + ",\"forceReindex\":true}",
                60, 0));
        int afterReindexMediaCount = countRows("SELECT COUNT(*) FROM doc_media_units WHERE doc_id = ? AND owner_user_id = ?", docId, USER_A);
        int afterReindexChunkCount = countRows("SELECT COUNT(*) FROM user_doc_chunks WHERE doc_id = ? AND owner_user_id = ?", docId, USER_A);
        assertEquals(initialMediaCount, afterReindexMediaCount,
                "Forced re-index must atomically replace media units (exact 1x count, never 2x)");
        assertEquals(initialChunkCount, afterReindexChunkCount,
                "Forced re-index must atomically replace chunks (exact 1x count, never 2x)");

        Map<String, Object> detailAfter = ingestionService.getDocumentDetail(USER_A, docId);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> secondMediaList = (List<Map<String, Object>>) detailAfter.get("mediaUnits");
        List<String> secondMediaIds = secondMediaList.stream().map(m -> String.valueOf(m.get("mediaId"))).toList();
        assertEquals(initialMediaCount, secondMediaIds.size());
        for (String oldId : firstMediaIds) {
            assertFalse(secondMediaIds.contains(oldId), "Stale med-* ID must be purged on re-index: " + oldId);
        }
        for (String oldKey : firstCosKeys) {
            assertEquals(-1L, cosStorage.headObjectContentLength(oldKey),
                    "Replaced derived figure blob must be pruned from storage: " + oldKey);
        }
        for (Map<String, Object> m : secondMediaList) {
            String k = m.get("cosKey") == null ? "" : String.valueOf(m.get("cosKey"));
            if (!k.isBlank()) {
                assertTrue(cosStorage.headObjectContentLength(k) > 0, "Fresh derived figure blob must exist: " + k);
            }
        }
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

    private static byte[] createSamplePdfWithTableAndChart() throws Exception {
        BufferedImage img = new BufferedImage(160, 100, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 160, 100);
        g.setColor(new Color(23, 107, 77));
        g.drawLine(20, 80, 140, 25);
        g.dispose();

        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            PDImageXObject pdImg = LosslessFactory.createFromImage(doc, img);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                String[][] rows = {
                        {"Stage", "Disease", "Agent"},
                        {"Bloom", "BrownRot", "Difenoconazole"},
                        {"YoungFruit", "ShotHole", "Kasugamycin"},
                        {"PreHarvest", "Cracking", "CalciumBoron"}
                };
                cs.setFont(PDType1Font.HELVETICA, 11);
                cs.beginText();
                cs.newLineAtOffset(50, 740);
                cs.showText("Table 1 Wushan Plum Annual Control Matrix");
                cs.endText();
                float y = 715;
                float[] xs = {50, 200, 360};
                for (String[] row : rows) {
                    for (int c = 0; c < row.length; c++) {
                        cs.beginText();
                        cs.newLineAtOffset(xs[c], y);
                        cs.showText(row[c]);
                        cs.endText();
                    }
                    y -= 20;
                }
                cs.drawImage(pdImg, 50, 440, 220, 130);
                cs.beginText();
                cs.newLineAtOffset(50, 420);
                cs.showText("Fig 2 Rainfall and fruit cracking rate line chart");
                cs.endText();
            }
            doc.save(baos);
            return baos.toByteArray();
        }
    }

    private static byte[] createScannedImageOnlyPdf() throws Exception {
        BufferedImage img = new BufferedImage(200, 160, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 200, 160);
        g.setColor(Color.DARK_GRAY);
        g.drawRect(10, 10, 180, 140);
        g.dispose();

        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            PDImageXObject pdImg = LosslessFactory.createFromImage(doc, img);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.drawImage(pdImg, 40, 300, 500, 400);
            }
            doc.save(baos);
            return baos.toByteArray();
        }
    }

    private static byte[] createNonAgriPdfWithImage() throws Exception {
        BufferedImage img = new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(30, 64, 175));
        g.fillRect(0, 0, 120, 80);
        g.dispose();

        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            PDImageXObject pdImg = LosslessFactory.createFromImage(doc, img);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(PDType1Font.HELVETICA, 12);
                cs.newLineAtOffset(50, 720);
                cs.showText("Q4 Corporate Travel Expense Policy and Finance Invoice Approval Rules");
                cs.endText();
                cs.drawImage(pdImg, 50, 520, 180, 120);
            }
            doc.save(baos);
            return baos.toByteArray();
        }
    }

    private static byte[] createSideBySideTwoFigurePdf() throws Exception {
        BufferedImage chartImg = new BufferedImage(160, 110, BufferedImage.TYPE_INT_RGB);
        Graphics2D g1 = chartImg.createGraphics();
        g1.setColor(Color.WHITE);
        g1.fillRect(0, 0, 160, 110);
        g1.setColor(new Color(23, 107, 77));
        g1.drawLine(15, 90, 145, 20);
        g1.dispose();

        BufferedImage leafImg = new BufferedImage(160, 110, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = leafImg.createGraphics();
        g2.setColor(new Color(55, 130, 60));
        g2.fillRect(0, 0, 160, 110);
        g2.setColor(new Color(120, 50, 40));
        g2.fillOval(50, 35, 35, 30);
        g2.dispose();

        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            PDImageXObject pdChart = LosslessFactory.createFromImage(doc, chartImg);
            PDImageXObject pdLeaf = LosslessFactory.createFromImage(doc, leafImg);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.setFont(PDType1Font.HELVETICA, 10);
                // Top 3-column table (must NOT leak into figure descriptions)
                String[][] rows = {
                        {"Stage", "Disease", "Agent"},
                        {"Bloom", "BrownRot", "Difenoconazole"},
                        {"YoungFruit", "ShotHole", "Kasugamycin"}
                };
                float y = 740;
                float[] xs = {50, 220, 390};
                for (String[] row : rows) {
                    for (int c = 0; c < row.length; c++) {
                        cs.beginText();
                        cs.newLineAtOffset(xs[c], y);
                        cs.showText(row[c]);
                        cs.endText();
                    }
                    y -= 18;
                }
                // Two side-by-side images at bottom: left chart (x=40..250), right leaf photo (x=320..530)
                cs.drawImage(pdChart, 40, 330, 210, 140);
                cs.drawImage(pdLeaf, 320, 330, 210, 140);
                // Both captions share the EXACT SAME Y coordinate (y=310)
                cs.beginText();
                cs.newLineAtOffset(40, 310);
                cs.showText("Fig 1: Monthly rainfall and plum cracking rate line chart");
                cs.endText();
                cs.beginText();
                cs.newLineAtOffset(320, 310);
                cs.showText("Fig 2: Wushan plum leaf bacterial shot-hole lesion photo");
                cs.endText();
            }
            doc.save(baos);
            return baos.toByteArray();
        }
    }

    private static byte[] createSamplePptxWithTableTitleAndChart() throws Exception {
        BufferedImage chartImg = new BufferedImage(200, 120, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = chartImg.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 200, 120);
        g.setColor(Color.BLUE);
        g.drawLine(20, 100, 180, 30);
        g.dispose();
        ByteArrayOutputStream imgOut = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(chartImg, "png", imgOut);

        try (var ppt = new org.apache.poi.xslf.usermodel.XMLSlideShow();
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            var slide = ppt.createSlide();
            var titleBox = slide.createTextBox();
            titleBox.setAnchor(new java.awt.geom.Rectangle2D.Double(30, 20, 640, 45));
            titleBox.setText("表1：巫山脆李裂果防治对照表");

            var picData = ppt.addPicture(imgOut.toByteArray(), org.apache.poi.sl.usermodel.PictureData.PictureType.PNG);
            var pic = slide.createPicture(picData);
            pic.setAnchor(new java.awt.geom.Rectangle2D.Double(80, 110, 380, 240));

            var capBox = slide.createTextBox();
            capBox.setAnchor(new java.awt.geom.Rectangle2D.Double(80, 360, 420, 40));
            capBox.setText("图2：2026年5-6月降雨量与裂果率趋势折线图");

            ppt.write(baos);
            return baos.toByteArray();
        }
    }

    private static Map<String, String> parseQueryParams(String url) {
        Map<String, String> out = new LinkedHashMap<>();
        int q = url.indexOf('?');
        if (q < 0) return out;
        for (String pair : url.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                out.put(pair.substring(0, eq),
                        java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return out;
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
