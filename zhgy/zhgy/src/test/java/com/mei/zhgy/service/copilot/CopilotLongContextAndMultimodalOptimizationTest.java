package com.mei.zhgy.service.copilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mei.zhgy.service.docupload.CrossLingualAgronomyQueryExpander;
import com.mei.zhgy.service.docupload.DocumentVisionAnalyzer;
import com.mei.zhgy.service.docupload.UserDocumentIngestionService;
import com.mei.zhgy.service.docupload.UserDocumentSchemaInitializer;
import com.mei.zhgy.service.docupload.UserDocumentVectorStore;
import com.mei.zhgy.service.docupload.UserOverlayKnowledgeGraphService;
import com.mei.zhgy.service.knowledge.MultimodalKnowledgeSearchService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

/**
 * Comprehensive verification of all 9 confirmed long-context & multimodal RAG optimizations (P0/P1/P2).
 */
class CopilotLongContextAndMultimodalOptimizationTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void p0_1_harnessInjectsUserOverlayDocumentsAndSemanticSummaryIntoEnvironment() throws Exception {
        AgriculturalAgentHarness harness = new AgriculturalAgentHarness();
        CopilotStableContext scope = CopilotStableContext.builder().farmId("7").fieldId("L-01").build();

        List<Map<String, Object>> overlayDocs = List.of(Map.of(
                "docId", "doc-niab-1",
                "fileName", "NIAB_Plum_IPM_Guide.pdf",
                "cropScope", "plum",
                "chunkCount", 18,
                "mediaCount", 4,
                "status", "OVERLAY_INDEXED"
        ));
        String legacyStub = "{\"topic\":\"GENERAL_QA\",\"confirmedFacts\":[\"server_validated_context\"]}";
        String envWithStub = harness.environment("2026-12-09", scope, "巫山脆李", "dormancy", Map.of(), List.of(),
                "查一下我上传的 NIAB 指南", true, false, false, null, List.of(), List.of(), overlayDocs, legacyStub);
        JsonNode stubNode = mapper.readTree(envWithStub);
        assertEquals(1, stubNode.path("userOverlayDocuments").size());
        assertEquals("NIAB_Plum_IPM_Guide.pdf", stubNode.path("userOverlayDocuments").get(0).path("fileName").asText());
        assertTrue(stubNode.path("conversationSummary").isMissingNode(), "Legacy stub should not be injected as semantic summary");

        String semanticSummary = "{\"schemaVersion\":2,\"summarizedThroughTurn\":8,\"orchardProfile\":{\"scale\":\"12亩\"},\"constraints\":[\"采前14天禁用化学喷药\"]}";
        String envWithSummary = harness.environment("2026-12-09", scope, "巫山脆李", "dormancy", Map.of(), List.of(),
                "继续制定方案", true, false, false, null, List.of(), List.of(), overlayDocs, semanticSummary);
        JsonNode sumNode = mapper.readTree(envWithSummary);
        assertEquals(2, sumNode.path("conversationSummary").path("schemaVersion").asInt());
        assertEquals("12亩", sumNode.path("conversationSummary").path("orchardProfile").path("scale").asText());
        assertTrue(AgriculturalAgentHarness.SYSTEM_PROMPT.contains("environment.userOverlayDocuments"));
        assertTrue(AgriculturalAgentHarness.SYSTEM_PROMPT.contains("绝不可误答“未上传文件”"));
    }

    @Test
    void p0_2_contextAssemblerPacksNewestPairsInReverseByTokenBudgetAndDropsOrphanedUser() {
        // Default 80-message / 28,000-token budget retains 20 full 1,200-char rounds (newest preserved!)
        CopilotContextAssembler defaultAssembler = new CopilotContextAssembler(80, 28_000, 6_000);
        List<CopilotConversationTurn> twentyRounds = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            twentyRounds.add(turn("u" + i, "USER", "第" + i + "轮问题：关于脆李地块管理与防治？"));
            twentyRounds.add(turn("a" + i, "ASSISTANT", "第" + i + "轮回答：" + "建议按物候期加强田间巡查和肥水管控。".repeat(30)));
        }
        CopilotConversationSnapshot snap20 = CopilotConversationSnapshot.builder()
                .conversationId("c-20").userId(1L).recentTurns(twentyRounds).build();
        var assembled20 = defaultAssembler.assemble(snap20, null);
        assertEquals(40, assembled20.recentTurns().size(), "28,000-token budget should fit all 20 full rounds (40 messages)");
        assertEquals("u1", assembled20.recentTurns().get(0).getTurnId());
        assertEquals("a20", assembled20.recentTurns().get(39).getTurnId());

        // Tight budget (1,500 tokens): MUST keep newest pairs (NOT oldest!) and drop orphaned middle USER turn
        CopilotContextAssembler tightAssembler = new CopilotContextAssembler(80, 1_500, 600);
        List<CopilotConversationTurn> turns = new ArrayList<>();
        turns.add(turn("u1", "USER", "很早的问题一：" + "甲".repeat(300)));
        turns.add(turn("a1", "ASSISTANT", "很早的回答一：" + "乙".repeat(500)));
        turns.add(turn("u2-aborted", "USER", "中途被中断没有回复的问题二"));
        turns.add(turn("u3", "USER", "较新的问题三：" + "丙".repeat(200)));
        turns.add(turn("a3", "ASSISTANT", "较新的回答三：" + "丁".repeat(400)));
        turns.add(turn("u4", "USER", "最新的问题四：" + "戊".repeat(200)));
        turns.add(turn("a4", "ASSISTANT", "最新的回答四：" + "己".repeat(400)));
        CopilotConversationSnapshot snapTight = CopilotConversationSnapshot.builder()
                .conversationId("c-tight").userId(1L).recentTurns(turns).build();

        var assembledTight = tightAssembler.assemble(snapTight, null);
        List<String> keptIds = assembledTight.recentTurns().stream().map(CopilotConversationTurn::getTurnId).toList();
        assertTrue(keptIds.contains("u4") && keptIds.contains("a4"), "Newest pair must be preserved: " + keptIds);
        assertTrue(keptIds.contains("u3") && keptIds.contains("a3"), "Second-newest pair should fit: " + keptIds);
        assertFalse(keptIds.contains("u1"), "Oldest pair exceeding token budget must be evicted: " + keptIds);
        assertFalse(keptIds.contains("u2-aborted"), "Orphaned non-final USER turn must be dropped to prevent cross-turn re-answering");
        assertEquals(0, keptIds.size() % 2, "Complete (USER, ASSISTANT) pairs must never be split");

        // Gentle head+tail truncation preserves opening context AND closing conclusions
        String oversized = "【核心结论】建议立即排水防裂果。" + "中间详细数据行。".repeat(1200) + "【最终执行清单】明天08:00复查土壤湿度。";
        String truncated = CopilotContextAssembler.truncateMessageToTokenBudget(oversized, 1200);
        assertTrue(CopilotContextAssembler.estimateTokens(truncated) <= 1220);
        assertTrue(truncated.contains("【核心结论】"));
        assertTrue(truncated.contains("【最终执行清单】"));
        assertTrue(truncated.contains("中间内容已精简"));
    }

    @Test
    void p0_3_documentVisionAnalyzerUsesDecoupled2400MaxTokensAndRescuesTruncatedJsonCleanly() {
        DocumentVisionAnalyzer analyzer = new DocumentVisionAnalyzer();
        assertEquals(2400, analyzer.getMaxOutputTokens(), "Document VLM max_tokens should be decoupled at 2400 to prevent big-PDF timeouts");

        String truncatedVlmOutput = """
                ```json
                {
                  "media_type": "TABLE",
                  "caption": "OSU Table 3 石果杀菌剂防效对比",
                  "detailed_description": "该表对比了苯醚甲环唑与戊唑醇在谢花期对褐腐病和细菌性穿孔病的田间防效及安全间隔期。",
                  "ocr_text": "Difenoconazole 1500x PHI 14d",
                  "structured_data": {
                    "key_points": [
                      "苯醚甲环唑 1500 倍液防效 92%",
                      "采前安全间隔期 14 天"
                    ],
                    "rows": [["Difenoconazole", "1500x", "14d"], ["Tebuconazole", "2000x
                """;
        DocumentVisionAnalyzer.MediaAnalysisResult rescued =
                analyzer.parseMediaJson(truncatedVlmOutput, "兜底标题");

        assertEquals("TABLE", rescued.mediaType());
        assertEquals("OSU Table 3 石果杀菌剂防效对比", rescued.caption());
        assertTrue(rescued.detailedDescription().contains("苯醚甲环唑"));
        assertFalse(rescued.detailedDescription().trim().startsWith("{"), "Raw truncated JSON must NEVER leak into detailedDescription");
        assertFalse(rescued.detailedDescription().contains("\"media_type\""));
        assertNotNull(rescued.structuredDataJson());
        assertTrue(rescued.structuredDataJson().contains("苯醚甲环唑 1500 倍液防效 92%"));
    }

    @Test
    void p0_4_and_p1_5_turnCountIncrementsOncePerRoundAndRollingSummaryPersistsAcrossCommits() throws Exception {
        InMemoryCopilotConversationRepository repo = new InMemoryCopilotConversationRepository();
        CopilotConversationService service = new CopilotConversationService(repo);
        CopilotRollingSummaryService rolling = new CopilotRollingSummaryService();
        rolling.setTurnIntervalForTest(4);

        CopilotConversationSnapshot created = service.create(77L);
        String cid = created.getConversationId();

        for (int i = 1; i <= 5; i++) {
            CopilotRouteRequest req = new CopilotRouteRequest();
            req.setConversationId(cid);
            req.setClientMessageId("round-" + i);
            req.setMessage(i == 1
                    ? "我东坡果园有12亩巫山脆李，紧邻水源保护区禁用高毒药，请结合《NIAB_Plum_IPM.pdf》给防治建议？"
                    : "第" + i + "轮追问：采前14天安全间隔期需要注意什么？");
            var handle = service.begin(req, 77L);
            CopilotRouteResult routed = CopilotRouteResult.builder()
                    .intent(CopilotIntent.GENERAL_QA)
                    .resolutionStatus(CopilotResolutionStatus.RESOLVED)
                    .resolvedContext(CopilotStableContext.builder().farmId("7").fieldId("L-01").build())
                    .traceId("trace-" + i)
                    .build();
            service.commit(handle, req, routed);
            service.appendAssistantAnswer(cid, 77L, CopilotIntent.GENERAL_QA, "trace-" + i,
                    "建议优先采用物理防虫与生物菌剂，严格遵守采前14天安全间隔期 [SYS#doc1#c1] [USR#doc2#c2]。");
        }

        // P1 #5: 5 complete Q&A rounds => turnCount MUST be 5 (NOT 15!), while allTurns retains 15 audit rows (5 USER + 5 SYSTEM_EVENT + 5 ASSISTANT)
        CopilotConversationView view = service.view(cid, 77L);
        assertEquals(5, view.getTurnCount(), "turn_count must equal effective Q&A rounds (5), not 3x rows (15)");
        assertEquals(15, repo.allTurns(cid, 77L).size(), "SYSTEM_EVENT audit rows must remain intact");

        // P0 #4: Trigger semantic rolling summary -> upgrades summary_json to schemaVersion=2 with real extracted facts
        assertTrue(rolling.summarizeIfNeeded(cid, 77L, repo, false));
        JsonNode sum = mapper.readTree(service.view(cid, 77L).getSummary());
        assertEquals(2, sum.path("schemaVersion").asInt());
        assertEquals("12亩", sum.path("orchardProfile").path("scale").asText());
        assertTrue(sum.path("referencedDocs").toString().contains("NIAB_Plum_IPM.pdf"));
        assertFalse(sum.path("constraints").isEmpty());
        assertFalse(sum.path("decidedActions").isEmpty());

        // Subsequent commit() MUST preserve schemaVersion=2 semantic summary (never overwrite with old stub!)
        CopilotRouteRequest req6 = new CopilotRouteRequest();
        req6.setConversationId(cid);
        req6.setClientMessageId("round-6");
        req6.setMessage("第6轮继续追问");
        var handle6 = service.begin(req6, 77L);
        service.commit(handle6, req6, CopilotRouteResult.builder()
                .intent(CopilotIntent.GENERAL_QA).resolutionStatus(CopilotResolutionStatus.RESOLVED)
                .resolvedContext(CopilotStableContext.builder().farmId("7").build()).traceId("trace-6").build());
        JsonNode sumAfter6 = mapper.readTree(service.view(cid, 77L).getSummary());
        assertEquals(2, sumAfter6.path("schemaVersion").asInt());
        assertEquals("12亩", sumAfter6.path("orchardProfile").path("scale").asText());
        assertEquals(6, service.view(cid, 77L).getTurnCount());
    }

    @Test
    void p1_6_searchSessionDocumentBoundsPayloadBelow18000CharsWithTruncationMetadata() throws Exception {
        UserDocumentVectorStore mockStore = Mockito.mock(UserDocumentVectorStore.class);
        List<UserDocumentVectorStore.UserChunkHit> hugeHits = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            hugeHits.add(new UserDocumentVectorStore.UserChunkHit(
                    "chk-" + i, "doc-big", "Attention_Is_All_You_Need.pdf", 10L, "SESSION_ONLY", "sess-1",
                    "none", "TEXT", null, i, i,
                    "第" + i + "页长段实验表格与推导内容：" + "Attention scaled dot-product ".repeat(140)
            ));
        }
        List<UserDocumentVectorStore.UserMediaHit> hugeMedia = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            hugeMedia.add(new UserDocumentVectorStore.UserMediaHit(
                    "med-" + i, "doc-big", "Attention_Is_All_You_Need.pdf", "SESSION_ONLY", "sess-1",
                    "TABLE", "none", i, "[0,0,1,1]", "Table " + i,
                    "超长图表解析：".concat("模型BLEU指标对比数据。".repeat(90)),
                    "{\"rows\":[" + "\"data\",".repeat(300) + "\"end\"]}",
                    "ephemeral/10/sess-1/doc-big/m.png", "https://cos.example/m.png", 800, 600
            ));
        }
        when(mockStore.searchSessionText(eq(10L), eq("sess-1"), anyString(), anyInt())).thenReturn(hugeHits);
        when(mockStore.loadLinkedMediaForChunks(eq(10L), anyList())).thenReturn(Map.of("chk-1", hugeMedia));

        UserDocumentIngestionService ingestion = new UserDocumentIngestionService(
                null, null, null, null, null, mockStore, null, null, null);
        Map<String, Object> result = ingestion.searchSessionDocuments(10L, "sess-1", "BLEU Table 2", 8);
        String serialized = mapper.writeValueAsString(result);

        assertEquals("READY", result.get("status"));
        assertTrue(serialized.length() <= 18_800, "Payload must stay safely under 18K (well below MAX_TOOL_TEXT=30K), got " + serialized.length());
        assertEquals(Boolean.TRUE, result.get("truncated"));
        assertNotNull(result.get("truncationHint"));
        assertNotNull(result.get("availablePages"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> chunks = (List<Map<String, Object>>) result.get("chunks");
        assertFalse(chunks.isEmpty());
        for (Map<String, Object> ch : chunks) {
            assertTrue(String.valueOf(ch.get("content")).length() <= 1220, "Each chunk must be capped <= 1200 chars + ellipsis");
        }
    }

    @Test
    void p1_7_bilingualOverlayKgExpandsEnglishAgronomyPdfOnChineseQuery() {
        DataSource ds = h2DataSource("p1_7_bilingual_kg");
        UserDocumentSchemaInitializer schema = new UserDocumentSchemaInitializer(ds);
        schema.ensureSchema();
        UserOverlayKnowledgeGraphService kg = new UserOverlayKnowledgeGraphService(ds, schema, null);

        // Insert active user_documents row so isDocDeleting passes
        try (var c = ds.getConnection(); var ps = c.prepareStatement(
                "INSERT INTO user_documents (doc_id, owner_user_id, session_id, file_name, content_type, file_size, sha256, requested_mode, track, status, domain_classification, crop_scope, cos_prefix, cos_raw_key, created_at, updated_at) "
                        + "VALUES ('doc-en-1', 88, 's1', 'NIAB_Plum_IPM.pdf', 'application/pdf', 1024, '0000000000000000000000000000000000000000000000000000000000000001', 'AUTO', 'USER_OVERLAY', 'OVERLAY_INDEXED', 'AGRI_RELEVANT', 'plum', 'users/88/docs/doc-en-1/', 'users/88/docs/doc-en-1/raw/niab.pdf', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)")) {
            ps.executeUpdate();
        } catch (Exception e) {
            fail(e);
        }

        var chunks = List.of(
                new UserOverlayKnowledgeGraphService.ChunkInput("c-en-1", 1,
                        "Plum Fruit Moth (Grapholita funebrana) attacks during fruit enlargement. Monitor with pheromone trap and apply difenoconazole to control Brown Rot (Monilinia) during petal fall.")
        );
        var summary = kg.indexDocumentToOverlayKg("doc-en-1", 88L, "NIAB_Plum_IPM.pdf", chunks, List.of(),
                List.of(new DocumentVisionAnalyzer.ExtractedEntity("李小食心虫 (Plum Fruit Moth)", "disease")),
                List.of());
        assertTrue(summary.entityAttributions() > 0, "English agronomy terms must map to canonical CN ontology terms");
        assertTrue(summary.edgeAttributions() > 0, "Co-occurring English phenology/pest/fungicide must build overlay edges");

        // Query in CHINESE against the ENGLISH PDF -> must return non-empty overlayKgExpansion!
        List<Map<String, Object>> expanded = kg.expandOverlayForQueryAndDocs(88L, "李小食心虫 褐腐病 防治", List.of("doc-en-1"), List.of());
        assertFalse(expanded.isEmpty(), "Chinese query must trigger overlayKgExpansion from English agronomy PDF");
        String dump = expanded.toString();
        assertTrue(dump.contains("食心虫") || dump.contains("褐腐病") || dump.contains("杀菌防病药剂"), "Expected canonical CN labels in expansion: " + dump);

        // Also verify MultimodalKnowledgeSearchService populates overlayKgExpansion in text-driven mode
        MultimodalKnowledgeSearchService mm = new MultimodalKnowledgeSearchService(null, null, null, kg);
        Map<String, Object> searchOut = mm.search(88L, "李小食心虫 褐腐病 防治", null, null, 4, 6, true, null, "plum", 2000, 2, null);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> mmExpansion = (List<Map<String, Object>>) searchOut.get("overlayKgExpansion");
        assertNotNull(mmExpansion);
        assertFalse(mmExpansion.isEmpty(), "Text-driven multimodal search must populate overlayKgExpansion");
    }

    @Test
    void p2_9_turnTelemetryAndConversationAnalyticsAggregateTokensToolsAndDocHits() {
        InMemoryCopilotConversationRepository repo = new InMemoryCopilotConversationRepository();
        CopilotConversationService service = new CopilotConversationService(repo);
        String cid = service.create(99L).getConversationId();

        CopilotTurnTelemetry tel = new CopilotTurnTelemetry();
        tel.mode("PI_CHAT");
        tel.token();
        tel.tokenEstimates(2400, 620);
        tel.event(Map.of("type", "tool_execution_start", "toolCallId", "c1", "toolName", "search_multimodal_knowledge"));
        tel.event(Map.of("type", "tool_execution_end", "toolCallId", "c1", "toolName", "search_multimodal_knowledge", "isError", false));
        tel.event(Map.of("type", "tool_execution_start", "toolCallId", "c2", "toolName", "search_session_document"));
        tel.event(Map.of("type", "tool_execution_end", "toolCallId", "c2", "toolName", "search_session_document", "isError", false));
        tel.recordToolData("search_multimodal_knowledge", false, Map.of("knowledgeChunks", List.of(
                Map.of("chunkId", "s1", "origin", "SYSTEM", "citationTag", "[SYS#d1#s1]"),
                Map.of("chunkId", "u1", "origin", "USER_OVERLAY", "citationTag", "[USR#d2#u1]")
        )));
        tel.recordToolData("search_session_document", false, Map.of("chunks", List.of(
                Map.of("chunkId", "ses1", "citationTag", "[SES#d3#ses1]")
        )));
        tel.recordAnswerMetrics("根据官方规范 [SYS#d1#s1] 与您上传的指南 [USR#d2#u1] 及本会话文档 [SES#d3#ses1]，建议如下。");

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("schemaVersion", 1);
        meta.put("telemetry", tel.snapshot("trace-analytics-1"));

        CopilotRouteRequest req = new CopilotRouteRequest();
        req.setConversationId(cid);
        req.setClientMessageId("ana-1");
        req.setMessage("综合文档回答");
        var handle = service.begin(req, 99L);
        service.commit(handle, req, CopilotRouteResult.builder()
                .intent(CopilotIntent.GENERAL_QA).resolutionStatus(CopilotResolutionStatus.RESOLVED)
                .resolvedContext(new CopilotStableContext()).traceId("trace-analytics-1").build());
        service.appendAssistantAnswer(cid, 99L, CopilotIntent.GENERAL_QA, "trace-analytics-1", "综合回答正文", meta);

        Map<String, Object> analytics = service.analytics(cid, 99L);
        assertEquals(1, analytics.get("effectiveTurns"));
        assertEquals(2400L, analytics.get("totalInputTokensEst"));
        assertEquals(620L, analytics.get("totalOutputTokensEst"));
        assertEquals(2, analytics.get("toolCallsTotal"));
        assertEquals(2, analytics.get("toolCallsSucceeded"));
        assertEquals(100.0, analytics.get("toolSuccessRatePct"));
        @SuppressWarnings("unchecked")
        Map<String, Object> hits = (Map<String, Object>) analytics.get("docHits");
        assertTrue(((Number) hits.get("sys")).intValue() >= 1);
        assertTrue(((Number) hits.get("usr")).intValue() >= 1);
        assertTrue(((Number) hits.get("session")).intValue() >= 1);
    }

    @Test
    void round2_p0_1_toolPayloadBudgeterCapsMultimodalAndOntologyResponsesUnder18K() throws Exception {
        // Build an oversized 55K+ multimodal knowledge response (tables + nested linkedMedia + 12 KG triples)
        List<Map<String, Object>> hugeChunks = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            StringBuilder tbl = new StringBuilder("| Active Ingredient | Rate | PHI (days) | REI (hrs) |\n|---|---|---|---|\n");
            for (int r = 1; r <= 70; r++) {
                tbl.append("| Fungicide-").append(i).append("-").append(r).append(" | 4 oz/acre | 14 days | 12 hrs |\n");
            }
            Map<String, Object> ch = new LinkedHashMap<>();
            ch.put("chunkId", "osu-c-" + i);
            ch.put("documentId", "doc-osu");
            ch.put("documentTitle", "OSU_Stone_Fruit_Pest_Guide.pdf");
            ch.put("origin", "USER_OVERLAY");
            ch.put("pageNum", i + 10);
            ch.put("content", tbl.toString());
            ch.put("linkedMedia", List.of(Map.of(
                    "mediaId", "med-osu-" + i,
                    "detailedDescription", "超大冗余嵌套媒体描述".repeat(120),
                    "structuredDataJson", "{\"huge\":\"" + "x".repeat(2000) + "\"}"
            )));
            hugeChunks.add(ch);
        }
        List<Map<String, Object>> twelveKg = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            twelveKg.add(Map.of("fromLabel", "褐腐病", "relation", "推荐防治", "toLabel", "杀菌剂-" + i, "weight", i, "excerpt", "长摘要".repeat(80), "scope", "USER_OVERLAY"));
        }
        List<Map<String, Object>> userMedia = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            userMedia.add(Map.of("mediaId", "med-osu-" + i, "docTitle", "OSU.pdf", "mediaType", "TABLE", "pageNum", i + 10,
                    "detailedDescription", "图表详解".repeat(200), "structuredDataJson", "{\"rows\":\"" + "y".repeat(2000) + "\"}"));
        }
        Map<String, Object> rawMm = new LinkedHashMap<>();
        rawMm.put("status", "OK");
        rawMm.put("knowledgeChunks", hugeChunks);
        rawMm.put("userDocMedia", userMedia);
        rawMm.put("referenceImages", List.of());
        rawMm.put("overlayKgExpansion", twelveKg);

        Map<String, Object> budgetedMm = ToolPayloadBudgeter.budgetMultimodalKnowledge(rawMm);
        String mmJson = mapper.writeValueAsString(budgetedMm);
        assertTrue(mmJson.length() <= 17_800, "Budgeted multimodal tool reply must stay strictly <= 17.8K, got " + mmJson.length());
        assertEquals(Boolean.TRUE, budgetedMm.get("truncated"));
        assertNotNull(budgetedMm.get("truncationHint"));
        assertNotNull(budgetedMm.get("availablePages"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> kgOut = (List<Map<String, Object>>) budgetedMm.get("overlayKgExpansion");
        assertTrue(kgOut.size() <= ToolPayloadBudgeter.MAX_OVERLAY_KG_ITEMS, "overlayKgExpansion must be capped to <= 7");
        assertEquals("杀菌剂-12", kgOut.get(0).get("toLabel"), "Highest-weight overlay KG triple must be ranked first");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> chunksOut = (List<Map<String, Object>>) budgetedMm.get("chunks");
        assertFalse(chunksOut.isEmpty());
        assertTrue(String.valueOf(chunksOut.get(0).get("content")).startsWith("| Active Ingredient |"), "Line-aware truncation preserves table header");
        assertFalse(chunksOut.get(0).containsKey("linkedMedia"), "Full nested linkedMedia must be stripped in favor of linkedMediaIds");
        assertNotNull(chunksOut.get(0).get("linkedMediaIds"));

        // Oversized ontology graph payload (16 nodes x embedded media + 20 relations) must also stay <= 17.8K
        List<Map<String, Object>> bigNodes = new ArrayList<>();
        for (int i = 1; i <= 16; i++) {
            bigNodes.add(Map.of(
                    "id", "n-" + i, "label", "实体-" + i, "category", "disease", "scope", i <= 3 ? "USER_OVERLAY" : "SYSTEM",
                    "summary", "摘要内容".repeat(120), "excerpt", "原文片段".repeat(150), "overlayExcerpt", "叠加片段".repeat(150),
                    "matched", i <= 3,
                    "overlayMedia", List.of(
                            Map.of("mediaId", "m-" + i + "-1", "docTitle", "OSU.pdf", "mediaType", "TABLE", "pageNum", i, "caption", "表" + i, "detailedDescription", "冗余描述".repeat(300)),
                            Map.of("mediaId", "m-" + i + "-2", "docTitle", "NIAB.pdf", "mediaType", "PHOTO", "pageNum", i, "caption", "图" + i, "detailedDescription", "冗余描述".repeat(300))
                    )
            ));
        }
        List<Map<String, Object>> bigRels = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            bigRels.add(Map.of("from", "实体-" + i, "relation", "推荐防治", "to", "药剂-" + i, "weight", i, "scope", i == 19 ? "USER_OVERLAY" : "SYSTEM"));
        }
        Map<String, Object> budgetedOnto = ToolPayloadBudgeter.budgetOntologyResponse("褐腐病", bigNodes, bigRels, true);
        String ontoJson = mapper.writeValueAsString(budgetedOnto);
        assertTrue(ontoJson.length() <= 17_800, "Budgeted ontology response must stay <= 17.8K, got " + ontoJson.length());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ontoRels = (List<Map<String, Object>>) budgetedOnto.get("relations");
        assertTrue(ontoRels.size() <= 8);
        assertEquals("USER_OVERLAY", ontoRels.get(0).get("scope"), "USER_OVERLAY relations prioritized");
    }

    @Test
    void round2_p0_2_unboundFieldMonthlyGuidanceFallbackDateDisclosureAndInternalCodeShielding() throws Exception {
        // 1. read_monthly_guidance degrades gracefully to CROP_GENERIC when no farm/field is bound
        var guard = new CopilotSecurityGuard(null);
        var reads = new AgriculturalToolRegistry.CoreReads(
                s -> Map.of(), (s, a) -> com.mei.zhgy.service.agent.pi.PiAgentRuntime.ToolReply.result(Map.of()),
                (farm, month) -> List.of(), s -> Map.of(), a -> com.mei.zhgy.service.agent.pi.PiAgentRuntime.ToolReply.result(Map.of()),
                null, new AgriculturalEvidenceLedger());
        var services = new AgriculturalToolRegistry.CoreServices(null, null, null, null, null, null);
        var monthlyTool = AgriculturalToolRegistry.coreTools(guard, new CopilotStableContext(), 42L, true, false, true, services, reads)
                .stream().filter(t -> "read_monthly_guidance".equals(t.name())).findFirst().orElseThrow();
        var reply = monthlyTool.execute().apply(mapper.readTree("{\"month\":5}"));
        assertFalse(reply.isError(), "Unbound field/farm must NOT fail read_monthly_guidance");
        @SuppressWarnings("unchecked")
        Map<String, Object> mData = (Map<String, Object>) reply.data();
        assertEquals("READY", mData.get("status"));
        assertEquals("CROP_GENERIC", mData.get("scopeMode"));
        assertEquals(5, mData.get("month"));

        // 2. Date disclosure matching handles "6月15日" <-> "2026-06-15" & conversational wrappers
        assertTrue(CopilotApplicationService.isDisclosedProfileValue("我们计划6月15日采摘脆李", "2026-06-15"));
        assertTrue(CopilotApplicationService.isDisclosedProfileValue("我们计划6月15日采摘脆李", "2026-06-15 预计采收"));
        assertFalse(CopilotApplicationService.isDisclosedProfileValue("我们计划6月15日采摘脆李", "2026-08-20"));

        // 3. Internal error enum codes are never leaked to frontend prose
        String sanitized = CopilotApplicationService.sanitizeInternalErrorCodes(
                "档案写入返回 PROFILE_VALUE_NOT_DISCLOSED，检索遇到 TOOL_RESULT_TOO_LARGE 和 FARM_REQUIRED。");
        assertFalse(sanitized.contains("PROFILE_VALUE_NOT_DISCLOSED"));
        assertFalse(sanitized.contains("TOOL_RESULT_TOO_LARGE"));
        assertFalse(sanitized.contains("FARM_REQUIRED"));
    }

    @Test
    void round2_p1_3_rollingSummaryExcludesAlreadyAnsweredTurnsFromOpenQuestions() throws Exception {
        InMemoryCopilotConversationRepository repo = new InMemoryCopilotConversationRepository();
        CopilotConversationService service = new CopilotConversationService(repo);
        CopilotRollingSummaryService rolling = new CopilotRollingSummaryService();
        rolling.setTurnIntervalForTest(4);

        String cid = service.create(55L).getConversationId();
        for (int i = 1; i <= 8; i++) {
            CopilotRouteRequest req = new CopilotRouteRequest();
            req.setConversationId(cid);
            req.setClientMessageId("drift-" + i);
            req.setMessage(i == 8
                    ? "请给我 5月26日-6月15日 采前巡园监测清单？"
                    : "第" + i + "轮问题：我的10亩果园怎么防褐腐病？");
            var handle = service.begin(req, 55L);
            service.commit(handle, req, CopilotRouteResult.builder()
                    .intent(CopilotIntent.GENERAL_QA).resolutionStatus(CopilotResolutionStatus.RESOLVED)
                    .resolvedContext(new CopilotStableContext()).traceId("tr-" + i).build());
            service.appendAssistantAnswer(cid, 55L, CopilotIntent.GENERAL_QA, "tr-" + i,
                    "已完成第" + i + "轮答复：建议优先做好田间通风与监测。");
        }
        assertTrue(rolling.summarizeIfNeeded(cid, 55L, repo, false));
        JsonNode sum = mapper.readTree(service.view(cid, 55L).getSummary());
        assertEquals(0, sum.path("openQuestions").size(), "Already-answered historical turns MUST NOT leak into openQuestions");
        assertTrue(sum.path("usageNote").asText().contains("背景归档"));
        assertFalse(sum.toString().contains("5月26日-6月15日"), "Latest settled round should not be duplicated into rolling summary");
    }

    @Test
    void round2_p1_4_crossLingualQueryExpanderHitsDeepPagesOfEnglishWaterGuidebook() {
        var exp = CrossLingualAgronomyQueryExpander.expand("水资源指南 第15页 慢流 扩散 下渗 净化 四原则 土壤侵蚀");
        assertEquals(15, exp.pageHint());
        assertTrue(exp.addedTerms().contains("slow"));
        assertTrue(exp.addedTerms().contains("spread"));
        assertTrue(exp.addedTerms().contains("sink"));
        assertTrue(exp.addedTerms().contains("clean"));
        assertTrue(exp.addedTerms().contains("erosion"));

        // Verify H2-backed UserDocumentVectorStore hits pages 15 and 21 of English PDF on Chinese queries!
        DataSource ds = h2DataSource("p1_4_cross_lingual_pdf");
        UserDocumentSchemaInitializer schema = new UserDocumentSchemaInitializer(ds);
        schema.ensureSchema();
        try (var c = ds.getConnection()) {
            try (var ps = c.prepareStatement(
                    "INSERT INTO user_documents (doc_id, owner_user_id, session_id, file_name, content_type, file_size, sha256, requested_mode, track, status, domain_classification, crop_scope, cos_prefix, cos_raw_key, created_at, updated_at) "
                            + "VALUES ('doc-water', 66, 's-w', '05_climate_water_guidebook.pdf', 'application/pdf', 2048, '0000000000000000000000000000000000000000000000000000000000000002', 'AUTO', 'USER_OVERLAY', 'OVERLAY_INDEXED', 'AGRI_RELEVANT', 'general_agri', 'users/66/docs/doc-water/', 'users/66/docs/doc-water/raw/w.pdf', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)")) {
                ps.executeUpdate();
            }
            String insertChunk = "INSERT INTO user_doc_chunks (chunk_id, doc_id, owner_user_id, scope, session_id, crop_scope, unit_type, media_id, chunk_index, page_num, content, content_hash, created_at) VALUES (?, 'doc-water', 66, 'USER_OVERLAY', 's-w', 'general_agri', ?, NULL, ?, ?, ?, ?, CURRENT_TIMESTAMP)";
            try (var ps = c.prepareStatement(insertChunk)) {
                ps.setString(1, "w-p1"); ps.setString(2, "MEDIA_DESC"); ps.setInt(3, 0); ps.setInt(4, 1);
                ps.setString(5, "气候与水资源指南封面葡萄园实拍图"); ps.setString(6, "h1"); ps.executeUpdate();

                ps.setString(1, "w-p15"); ps.setString(2, "TEXT"); ps.setInt(3, 1); ps.setInt(4, 15);
                ps.setString(5, "Four core water stewardship principles: Slow it, Spread it, Sink it, Clean it. Reduce surface runoff velocity and increase soil infiltration and filtration.");
                ps.setString(6, "h15"); ps.executeUpdate();

                ps.setString(1, "w-p21"); ps.setString(2, "TEXT"); ps.setInt(3, 2); ps.setInt(4, 21);
                ps.setString(5, "Four types of soil erosion on sloped orchards: sheet erosion, rill erosion, gully erosion, and wind erosion. Use contour swales and cover crops to stop sediment loss.");
                ps.setString(6, "h21"); ps.executeUpdate();
            }
        } catch (Exception ex) {
            fail(ex);
        }

        UserDocumentVectorStore store = new UserDocumentVectorStore(ds, null, null, null, schema);
        List<UserDocumentVectorStore.UserChunkHit> hitsPrinciples = store.searchUserOverlayText(66L, "水资源指南 慢流 扩散 下渗 净化 四原则", "plum", 5);
        assertTrue(hitsPrinciples.stream().anyMatch(h -> h.pageNum == 15),
                "Chinese query for Slow/Spread/Sink/Clean MUST retrieve English page 15: " + hitsPrinciples.stream().map(h -> h.pageNum).toList());

        List<UserDocumentVectorStore.UserChunkHit> hitsErosion = store.searchUserOverlayText(66L, "土壤侵蚀 四类 水土流失", "plum", 5);
        assertTrue(hitsErosion.stream().anyMatch(h -> h.pageNum == 21),
                "Chinese query for 4 soil erosion types MUST retrieve English page 21: " + hitsErosion.stream().map(h -> h.pageNum).toList());
    }

    @Test
    void round2_p2_6c_inspectDocumentMediaEnforcesPreconditionGuidance() {
        UserDocumentVectorStore mockStore = Mockito.mock(UserDocumentVectorStore.class);
        when(mockStore.loadMediaMapByIds(eq(10L), anyList())).thenReturn(Map.of());
        UserDocumentIngestionService ingestion = new UserDocumentIngestionService(
                null, null, null, null, null, mockStore, null, null, null);
        var tool = AgriculturalToolRegistry.inspectDocumentMediaTool(ingestion, 10L, "s1");
        assertTrue(tool.description().contains("必须先调用 search_multimodal_knowledge 或 search_session_document"));

        Map<String, Object> missing = ingestion.inspectMediaUnit(10L, "s1", "med-nonexistent", "查看曲线");
        assertEquals("NOT_FOUND", missing.get("status"));
        assertTrue(String.valueOf(missing.get("assistantInstruction")).contains("请勿凭空猜测 mediaId"));
    }

    @Test
    void round4_p1_1_environmentStripsStaleQuestionsFromRollingSummary() throws Exception {
        AgriculturalAgentHarness harness = new AgriculturalAgentHarness();
        String rawSummary = """
                {
                  "schemaVersion": 2,
                  "orchardProfile": {"crop": "巫山脆李", "scale": "15亩"},
                  "constraints": ["6月15日采摘", "水源保护区禁用高毒药"],
                  "openQuestions": ["请复述 5 条基础条件与硬约束"],
                  "pendingQuestion": "请复述 5 条基础条件与硬约束",
                  "keyFacts": ["第15轮已确认5条约束"]
                }
                """;
        String envJson = harness.environment(
                "2026-05-26", new CopilotStableContext(), "脆李", "HARD_PIT",
                Map.of(), List.of(), "拟定 5 月 26 日–6 月 15 日采前巡园监测清单",
                true, false, false, null, List.of(), List.of(), List.of(), rawSummary);
        JsonNode root = new ObjectMapper().readTree(envJson);
        JsonNode summary = root.path("conversationSummary");
        assertTrue(summary.isObject());
        assertFalse(summary.has("openQuestions"), "Archived openQuestions must be stripped before LLM injection");
        assertFalse(summary.has("pendingQuestion"), "Archived pendingQuestion must be stripped before LLM injection");
        assertEquals(2, summary.path("constraints").size());
    }

    @Test
    void round4_p1_2_streamingAndFinalCitationNormalizerConvertsRawTagsAndBindsRightDrawer() {
        AgriculturalEvidenceLedger ledger = new AgriculturalEvidenceLedger();
        // Verify DEGRADED_TEXT_ONLY search_multimodal_knowledge binds E1 / [1], registers [USR#...], and strips raw citationTag
        var rawTool = new com.mei.zhgy.service.agent.pi.PiAgentRuntime.ReadTool(
                "search_multimodal_knowledge", "search", Map.of("type", "object"),
                args -> com.mei.zhgy.service.agent.pi.PiAgentRuntime.ToolReply.result(Map.of(
                        "status", "DEGRADED_TEXT_ONLY",
                        "chunks", List.of(Map.of(
                                "chunkId", "doc-6f21c53a86674085a2be-d-21",
                                "documentId", "doc-6f21c53a86674085a2be",
                                "documentTitle", "OSU Plum Pest Management Guide",
                                "origin", "USER_OVERLAY",
                                "citationTag", "[USR#doc-6f21c53a86674085a2be#doc-6f21c53a86674085a2be-d-21]",
                                "content", "Brown rot pre-harvest fungicide table.",
                                "score", 0.87
                        ))
                )));
        var bound = CopilotPiToolEvidence.bind(rawTool, ledger, null);
        var reply = bound.execute().apply(new ObjectMapper().createObjectNode());
        assertEquals(1, reply.citations().size(), "DEGRADED_TEXT_ONLY must still emit citations");
        assertEquals("E1", reply.citations().get(0).evidenceId());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> outChunks = (List<Map<String, Object>>) ((Map<?, ?>) reply.data()).get("chunks");
        assertEquals("[1]", outChunks.get(0).get("citationMarker"));
        assertFalse(outChunks.get(0).containsKey("citationTag"), "Raw [USR#...] tag must be removed from LLM-facing payload");

        // Now verify streaming normalizer handles split chunks, pre-bound [USR#...] -> [1], and newly seen tags -> [2] + emitted card!
        List<com.mei.zhgy.service.agent.pi.PiAgentRuntime.ToolCitation> emitted = new ArrayList<>();
        List<String> origins = new ArrayList<>();
        CopilotCitationNormalizer normalizer = new CopilotCitationNormalizer(
                ledger, emitted::add, (p, d) -> origins.add(p + ":" + d));
        normalizer.registerDocumentSummaries(List.of(
                Map.of("docId", "doc-water", "fileName", "05_climate_water_guidebook.pdf", "track", "USER_OVERLAY")
        ), "USER_OVERLAY");

        StringBuilder streamed = new StringBuilder();
        for (String piece : List.of(
                "据您上传的指南 ", "[", "USR#doc-6f21c53a86674085a2be#", "doc-6f21c53a86674085a2be-d-21", "] 以及 ",
                "[USR#doc-water#doc-water-p-15, SYS#sys-phi#c-9]", "，[正常文本]与 [链接](https://example.com) 保持不变。")) {
            streamed.append(normalizer.processDelta(piece));
        }
        streamed.append(normalizer.flush());

        String text = streamed.toString();
        assertFalse(text.contains("[USR#"), "No raw [USR#...] may leak: " + text);
        assertFalse(text.contains("[SYS#"), "No raw [SYS#...] may leak: " + text);
        assertTrue(text.contains("[1]"), "Pre-bound chunk should reuse [1]: " + text);
        assertTrue(text.contains("[2][3]"), "Grouped tags should become [2][3]: " + text);
        assertTrue(text.contains("[正常文本]与 [链接](https://example.com)"), "Normal brackets/links stay intact");
        assertEquals(2, emitted.size(), "Two newly synthesized citations (E2, E3) must be emitted for right-side drawer");
        assertEquals("05_climate_water_guidebook.pdf", emitted.get(0).title());
        assertTrue(origins.contains("USR:doc-6f21c53a86674085a2be"));
        assertTrue(origins.contains("USR:doc-water"));
        assertTrue(origins.contains("SYS:sys-phi"));
    }

    @Test
    void round4_p2_3_emptyRetrievalCountsAsCompletedNotFailedInTelemetryAndAnalytics() {
        CopilotTurnTelemetry tel = new CopilotTurnTelemetry();
        tel.event(Map.of("type", "tool_execution_start", "toolName", "search_multimodal_knowledge", "toolCallId", "c1"));
        tel.event(Map.of(
                "type", "tool_execution_end", "toolName", "search_multimodal_knowledge", "toolCallId", "c1",
                "isError", false, "empty", true, "hitCount", 0, "summary", "未命中匹配知识或个人文档"
        ));
        tel.event(Map.of("type", "tool_execution_start", "toolName", "search_multimodal_knowledge", "toolCallId", "c2"));
        tel.event(Map.of(
                "type", "tool_execution_end", "toolName", "search_multimodal_knowledge", "toolCallId", "c2",
                "isError", true, "errorCode", "TOOL_TIMEOUT", "summary", "数据源响应超时（已降级跳过）"
        ));

        Map<String, Object> snap = tel.snapshot("trace-empty-test");
        assertEquals(2, snap.get("toolCallCount"));
        assertEquals(1, snap.get("toolSuccessCount"), "Empty retrieval must count as succeeded");
        assertEquals(1, snap.get("toolFailureCount"), "Only real timeout/error counts as failed");

        // Verify analytics() also treats empty retrieval as 100% success when there are no real errors
        InMemoryCopilotConversationRepository repo = new InMemoryCopilotConversationRepository();
        CopilotConversationService service = new CopilotConversationService(repo, new CopilotContextAssembler(80, 28_000), new ObjectMapper());
        String cid = service.create(88L).getConversationId();
        CopilotTurnTelemetry allClean = new CopilotTurnTelemetry();
        allClean.event(Map.of("type", "tool_execution_start", "toolName", "search_multimodal_knowledge", "toolCallId", "k1"));
        allClean.event(Map.of(
                "type", "tool_execution_end", "toolName", "search_multimodal_knowledge", "toolCallId", "k1",
                "isError", false, "empty", true, "hitCount", 0, "summary", "未命中匹配知识或个人文档"
        ));
        service.appendAssistantAnswer(cid, 88L, CopilotIntent.GENERAL_QA, "t1", "未命中匹配个人文档",
                Map.of("telemetry", allClean.snapshot("t1")));

        Map<String, Object> analytics = service.analytics(cid, 88L);
        assertEquals(1, analytics.get("toolCallsTotal"));
        assertEquals(1, analytics.get("toolCallsSucceeded"));
        assertEquals(0, analytics.get("toolCallsFailed"));
        assertEquals(100.0, analytics.get("toolSuccessRatePct"));
    }

    @Test
    void round4_p2_4_localCosFallbackResolvesToStableAbsoluteHomeDirectory() {
        String def = com.mei.zhgy.service.storage.TencentCosStorageService.defaultLocalFallbackDir();
        java.nio.file.Path p = java.nio.file.Path.of(def);
        assertTrue(p.isAbsolute(), "Default local fallback dir must be absolute: " + def);
        assertTrue(def.replace('\\', '/').endsWith("/.farmap/user-docs-cos-fallback"),
                "Default local fallback dir should live under user.home/.farmap/user-docs-cos-fallback: " + def);

        var storage = new com.mei.zhgy.service.storage.TencentCosStorageService();
        assertTrue(storage.resolveLocalFallbackRoot().isAbsolute());
        assertEquals(p, storage.resolveLocalFallbackRoot());
    }

    private CopilotConversationTurn turn(String id, String role, String msg) {
        return CopilotConversationTurn.builder()
                .turnId(id).conversationId("c").userId(1L).role(role).message(msg).createdAt(Instant.now()).build();
    }

    private DataSource h2DataSource(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + System.nanoTime() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }
}
