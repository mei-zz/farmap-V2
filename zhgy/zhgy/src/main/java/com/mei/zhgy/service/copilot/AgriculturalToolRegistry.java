package com.mei.zhgy.service.copilot;

import com.mei.zhgy.dto.DiagnosisAnalyzeRequest;
import com.mei.zhgy.service.agent.AgentRun;
import com.mei.zhgy.service.agent.AgentRuntime;
import com.mei.zhgy.service.copilot.CopilotSecurityGuard.ToolScope;
import com.mei.zhgy.service.agent.pi.PiAgentRuntime.ReadTool;
import com.mei.zhgy.service.agent.pi.PiAgentRuntime.ToolReply;
import com.mei.zhgy.service.agriculture.CropResolver;
import com.mei.zhgy.service.agriculture.PhenologyService;
import com.mei.zhgy.service.field.FarmFieldService;
import com.mei.zhgy.service.historical.HistoricalCaseSearchService;
import com.mei.zhgy.service.agent.AgronomyPolicyEngineService;
import com.mei.zhgy.service.knowledge.AgriculturalStructuredKnowledgeService;
import com.mei.zhgy.service.knowledge.AgronomyOntologyGraphService;
import com.mei.zhgy.service.knowledge.MultimodalKnowledgeSearchService;
import com.mei.zhgy.service.knowledge.PlumDefenseKnowledgeService;
import com.mei.zhgy.service.maturity.FarmMaturityService;
import com.mei.zhgy.service.operations.OperationsTaskViewService;
import com.mei.zhgy.service.rag.VisualEvidenceRetriever;
import com.mei.zhgy.service.reference.ReferenceImageAttacher;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static com.mei.zhgy.service.copilot.CopilotToolArguments.*;

/** Registers domain service adapters for an authenticated tool scope. */
@Service
public class AgriculturalToolRegistry {
    private final CopilotSecurityGuard guard;
    private final FarmFieldService fields;
    private final OperationsTaskViewService tasks;
    private final ReferenceImageAttacher atlas;
    private final HistoricalCaseSearchService history;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.mei.zhgy.service.historical.ReviewedCaseTextSearch reviewedCases;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AgriculturalStructuredKnowledgeService structuredAgronomy;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AgronomyOntologyGraphService agronomyOntology;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MultimodalKnowledgeSearchService multimodalKnowledge;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AgronomyPolicyEngineService agronomyPolicyEngine;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TavilyWebSearchService tavilyWebSearch;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.mei.zhgy.service.operations.OperationsTaskService operationsTaskService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.mei.zhgy.service.camera.FarmCameraService farmCameraService;
    private final VisualEvidenceRetriever visual;
    private final FarmMaturityService maturity;
    private final CropResolver crops;
    private final PhenologyService phenology;

    public AgriculturalToolRegistry(FarmFieldService fields, OperationsTaskViewService tasks, ReferenceImageAttacher atlas,
                                    HistoricalCaseSearchService history, VisualEvidenceRetriever visual,
                                    FarmMaturityService maturity, CropResolver crops, PhenologyService phenology) {
        this.fields = fields;
        this.guard = new CopilotSecurityGuard(fields);
        this.tasks = tasks;
        this.atlas = atlas;
        this.history = history;
        this.visual = visual;
        this.maturity = maturity;
        this.crops = crops;
        this.phenology = phenology;
    }

    record CoreServices(FarmFieldService fields, com.mei.zhgy.service.CurrentWeatherService weather,
                        AgriculturalWeatherAdvisor weatherAdvisor, CopilotLongTermMemoryService memories,
                        FarmMaturityService maturity, com.mei.zhgy.service.agent.AgentRuntime workflows,
                        com.mei.zhgy.service.map.FarmMapDataService mapData,
                        com.mei.zhgy.service.camera.FarmCameraService cameras) {
        CoreServices(FarmFieldService fields, com.mei.zhgy.service.CurrentWeatherService weather,
                     AgriculturalWeatherAdvisor weatherAdvisor, CopilotLongTermMemoryService memories,
                     FarmMaturityService maturity, com.mei.zhgy.service.agent.AgentRuntime workflows) {
            this(fields, weather, weatherAdvisor, memories, maturity, workflows, null, null);
        }
    }

    record CoreReads(java.util.function.Function<CopilotSecurityGuard.ToolScope, Map<String, Object>> fieldFacts,
                     java.util.function.BiFunction<CopilotSecurityGuard.ToolScope, CopilotToolArguments, ToolReply> knowledge,
                     java.util.function.BiFunction<Integer, Integer, List<Map<String, Object>>> monthly,
                     java.util.function.Function<CopilotStableContext, Map<String, Object>> orchardProfile,
                     java.util.function.Function<CopilotToolArguments, ToolReply> previousAnalysis,
                     String currentReport, AgriculturalEvidenceLedger evidence) {}

    static List<ReadTool> coreTools(CopilotSecurityGuard guard, CopilotStableContext active, Long actor,
                                    boolean harness, boolean drafting, boolean canRender, CoreServices services,
                                    CoreReads reads) {
        var farmFieldService = services.fields();
        var currentWeatherService = services.weather();
        var agriculturalWeather = services.weatherAdvisor();
        var memories = services.memories();
        var maturityService = services.maturity();
        var agentRuntime = services.workflows();
        var farmMapDataService = services.mapData();
        var farmCameraService = services.cameras();
        var farm = integer("farmId", "农场编号，默认选中农场", 1, Integer.MAX_VALUE);
        var field = text("fieldId", "授权农场内的地块 ID 或完整名称，默认选中地块", 128);
        var runId = text("runId", "所查询的业务运行编号，默认当前报告或工作流", 128);
        List<ReadTool> tools = new ArrayList<>();
        tools.add(tool("read_field_context", "实时读取授权地块的事实、作物与物候。可指定同一农场内的其他地块。",
                args -> {
                    ToolScope scope = guard.authorize(active, args.integer("farmId"), args.text("fieldId"), true, actor);
                    Map<String, Object> facts = reads.fieldFacts().apply(scope);
                    if (canRender && harness && "plum".equals(facts.get("crop")) && "READY".equals(facts.get("fieldFactsStatus"))) {
                        var timeline = new LinkedHashMap<String, Object>();
                        timeline.put("fieldName", facts.get("fieldName"));
                        timeline.put("crop", facts.get("cropLabel"));
                        timeline.put("date", facts.get("currentDate"));
                        timeline.put("current", facts.get("currentGrowthStageLabel"));
                        timeline.put("previous", facts.get("previousGrowthStageLabel"));
                        timeline.put("next", facts.get("nextGrowthStageLabel"));
                        timeline.put("registered", facts.get("registeredGrowthStageLabel"));
                        timeline.put("seasonal", facts.get("dateDerivedGrowthStageLabel"));
                        timeline.put("stages", facts.get("orderedPhenologyStages"));
                        timeline.put("daysUntilNext", facts.get("daysUntilNextPhenologyStage"));
                        timeline.put("basis", facts.get("phenologyBasis"));
                        timeline.put("effectiveDate", facts.get("phenologyEffectiveDate"));
                        timeline.put("accumulatedTemperature", facts.get("accumulatedTemperature"));
                        timeline.put("thermalTarget", facts.get("thermalTarget"));
                        timeline.put("temperatureMeasuredOn", facts.get("temperatureMeasuredOn"));
                        timeline.put("fieldId", scope.fieldId());
                        timeline.put("expectedRegisteredStage", facts.get("expectedRegisteredStage"));
                        timeline.put("calibrationTarget", facts.get("calibrationTarget"));
                        timeline.put("review", Boolean.TRUE.equals(facts.get("stageMismatch")));
                        facts.put("uiBlockEmitted", true);
                        return new ToolReply(facts, Map.of("componentType", "PlumPhenologyTimeline", "title", "脆李物候时间线",
                                "blockKey", "phenology-" + scope.fieldId(), "data", Map.of("phenologyTimeline", timeline)), false);
                    }
                    return ToolReply.result(facts);
                }, farm, field));
        tools.add(tool(!harness ? "read_agricultural_knowledge" : "search_agricultural_knowledge",
                "用具体检索词查询农业知识，支持重新检索，可限定作物、地块、物候和类别。",
                args -> {
                    ToolScope scope = guard.authorize(active, args.integer("farmId"), args.text("fieldId"), true, actor);
                    return reads.knowledge().apply(scope, args);
                }, requiredText("query", "要查找的农业问题或关键词", 800), farm, field,
                text("crop", "标准作物名称或代码，默认从地块或问题确定", 64),
                text("growthStage", "已知目标物候阶段的名称或代码", 64), integer("topK", "最多返回几条证据", 1, 8),
                enumeration("category", "知识类别", false, "物候", "病虫害", "水肥", "修剪", "采收", "安全间隔期"),
                text("productId", "可选的具体登记药剂编号，用于查已核验的标签和安全间隔", 128)));
        if (farmFieldService != null) {
            tools.add(tool("list_farm_fields", "查询授权农场的地块目录和空间坐标；需要全园或局部定位地图时设 includeMap=true。",
                    args -> {
                        String requestedScope = args.text("focusScope");
                        String requestedFieldId = args.text("fieldId");
                        String requestedCameraId = args.text("cameraId");
                        String requestedPartitionMode = args.text("partitionMode");
                        boolean useSelectedField = "field".equalsIgnoreCase(requestedScope) && requestedFieldId == null;
                        ToolScope scope = guard.authorize(active, args.integer("farmId"), requestedFieldId, useSelectedField, actor);
                        if (scope.farmId() == null) return ToolReply.error("FARM_REQUIRED");
                        var authorizedFields = farmFieldService.list(scope.farmId(), actor);
                        List<Map<String, Object>> fields = authorizedFields.stream().limit(40)
                                .map(item -> data("fieldId", item.getFieldId(), "name", item.getName(), "crop", item.getCrop(),
                                        "area", item.getArea(), "latitude", item.getLatitude(), "longitude", item.getLongitude()))
                                .toList();
                        CopilotSpatialMapSupport.SpatialCard spatialCard = args.bool("includeMap", false) && canRender && harness
                                ? CopilotSpatialMapSupport.buildSpatialMapCard(
                                        scope.farmId(), actor, authorizedFields, requestedScope,
                                        scope.fieldId() != null ? scope.fieldId() : requestedFieldId,
                                        requestedCameraId, requestedPartitionMode, farmMapDataService, farmCameraService)
                                : null;
                        boolean emitted = spatialCard != null && spatialCard.hasAnyGeometry();
                        int cameraCount = emitted && spatialCard.data().get("cameras") instanceof List<?> camList ? camList.size() : 0;
                        return new ToolReply(data("status", "READY", "fields", fields, "fieldCount", authorizedFields.size(),
                                "cameraCount", cameraCount,
                                "focusScope", emitted ? spatialCard.data().get("focusScope") : null,
                                "truncated", authorizedFields.size() > fields.size(), "uiBlockEmitted", emitted),
                                emitted ? data("componentType", spatialCard.componentType(), "title", spatialCard.title(),
                                        "blockKey", spatialCard.blockKey(), "data", spatialCard.data()) : null, false);
                    }, farm, bool("includeMap", "是否附加地块与摄像头空间分布地图"),
                    enumeration("focusScope", "地图视角范围", false, "farm", "field", "camera"),
                    field, text("cameraId", "局部定位的摄像头ID、序列号或名称", 128),
                    enumeration("partitionMode", "空间微区划分方式", false, "cameras", "fields")));
        }
        if (currentWeatherService != null) {
            tools.add(tool("read_current_weather", "实时查询农场天气和预报。includeSprayWindow 可增加未来72小时农事天气评估。",
                    args -> {
                        boolean includeWindows = args.bool("includeSprayWindow", false) && agriculturalWeather != null;
                        ToolScope scope = guard.authorize(active, args.integer("farmId"), args.text("fieldId"), includeWindows, actor);
                        if (scope.farmId() == null) return ToolReply.error("FARM_REQUIRED");
                        LocalDate date = args.date("date");
                        var weather = includeWindows ? currentWeatherService.get(scope.farmId(), actor, true)
                                : currentWeatherService.get(scope.farmId(), actor);
                        if (weather == null) return ToolReply.error("WEATHER_UNAVAILABLE");
                        if (includeWindows) {
                            String cropCode = null;
                            String phenologyStage = null;
                            if (scope.fieldId() != null && farmFieldService != null) {
                                var fieldRecord = farmFieldService.get(scope.fieldId(), actor);
                                var crop = new CropResolver().resolve(fieldRecord.getCrop());
                                cropCode = crop.ready() ? crop.code() : null;
                                phenologyStage = fieldRecord.getGrowthStage();
                            }
                            var assessment = agriculturalWeather.forecast(scope.farmId(), actor, date, args.date("expectedHarvestDate"),
                                    phenologyStage, scope.fieldId(), cropCode, args.text("productId"));
                            var report = new LinkedHashMap<String, Object>();
                            report.put("status", weather.status());
                            report.put("weather", weather);
                            report.put("farmId", scope.farmId());
                            report.put("fieldId", scope.fieldId());
                            if (date != null) report.put("date", date.toString());
                            report.put("sprayAssessment", assessment);
                            report.put("uiBlockEmitted", canRender);
                            return new ToolReply(report, !canRender ? null : Map.of("componentType", "SprayWeatherWindowCard", "title", "未来农事作业天气",
                                    "blockKey", "SprayWeatherWindowCard:farm:" + scope.farmId(), "data", assessment,
                                    "status", "READY".equals(assessment.get("status")) ? "ready" : "unavailable"), false);
                        }
                        if (date == null) return new ToolReply(weather, Map.of("weather", weather), false);
                        var day = weather.forecast() == null ? null : weather.forecast().stream()
                                .filter(item -> date.toString().equals(item.date())).findFirst().orElse(null);
                        if (day == null) return ToolReply.error("READY".equals(weather.status()) ? "DATE_OUTSIDE_FORECAST" : "WEATHER_UNAVAILABLE");
                        return new ToolReply(Map.of("status", "READY", "date", date.toString(), "forecast", day),
                                Map.of("weather", weather), false);
                    }, farm, field, text("date", "预报日期，YYYY-MM-DD；省略时返回当前观测和可用预报", 10),
                    CopilotToolArguments.bool("includeSprayWindow", "评估未来72小时天气，不代表标签或认证已核验"),
                    text("expectedHarvestDate", "用户已明确给出的预计采收日期，YYYY-MM-DD", 10),
                    text("productId", "用户明确指定的登记药剂编号", 128)));
        }
        if (reads.monthly() != null) {
            tools.add(tool("read_monthly_guidance", "查询授权农场指定月份的已登记农事指导；若当前会话未绑定农场或地块，自动降级返回品种级通用月度农事指导。",
                    args -> {
                        ToolScope scope = guard.authorize(active, args.integer("farmId"), null, false, actor);
                        Integer month = args.integer("month");
                        if (month == null) month = LocalDate.now(AgriculturalWeatherAdvisor.FARM_ZONE).getMonthValue();
                        Integer effectiveFarmId = scope.farmId();
                        if (effectiveFarmId == null && farmFieldService != null) {
                            try {
                                var farms = farmFieldService.accessibleFarms(actor);
                                if (farms != null && !farms.isEmpty() && farms.get(0) != null) {
                                    effectiveFarmId = farms.get(0).getId();
                                }
                            } catch (RuntimeException ignored) { /* degrade gracefully to crop-generic monthly guidance */ }
                        }
                        if (effectiveFarmId != null) {
                            List<Map<String, Object>> farmEntries = reads.monthly().apply(effectiveFarmId, month);
                            if (farmEntries != null && !farmEntries.isEmpty()) {
                                return ToolReply.result(data(
                                        "status", "READY",
                                        "scopeMode", scope.farmId() != null ? "FARM_BOUND" : "DEFAULT_ACCESSIBLE_FARM",
                                        "farmId", effectiveFarmId,
                                        "month", month,
                                        "entries", farmEntries
                                ));
                            }
                        }
                        return ToolReply.result(genericMonthlyPlumGuidance(month));
                    }, farm, integer("month", "月份，默认当前月", 1, 12)));
        }
        if (memories != null) {
            tools.add(tool(!harness ? "read_user_preferences" : "read_orchard_memory",
                    "读取已明确保存的果园画像、农场约束与沟通偏好。",
                    args -> {
                        ToolScope scope = guard.authorize(active, args.integer("farmId"), args.text("fieldId"), true, actor);
                        var preferences = new LinkedHashMap<String, com.mei.zhgy.service.copilot.CopilotLongTermMemory>();
                        memories.retrieve(actor, context(scope), null).stream().filter(item -> !item.getType().isProfileFact())
                                .forEach(item -> preferences.putIfAbsent(item.getKey(), item));
                        if (scope.farmId() != null) memories.retrieve(actor, new CopilotStableContext(), null)
                                .forEach(item -> preferences.putIfAbsent(item.getKey(), item));
                        var values = preferences.values().stream().limit(20)
                                .map(item -> Map.of("scope", item.getScope().name(), "type", item.getType().name(),
                                        "key", item.getKey(), "value", item.getValue())).toList();
                        Map<String, Object> profile = new LinkedHashMap<>(reads.orchardProfile().apply(context(scope)));
                        if (scope.fieldId() != null) {
                            var record = farmFieldService.get(scope.fieldId(), actor);
                            profile.put("fieldId", record.getFieldId());
                            profile.put("name", record.getName());
                            profile.put("crop", record.getCrop());
                            profile.put("area", record.getArea());
                        }
                        return ToolReply.result(Map.of("orchardProfile", profile, "preferences", values));
                    }, farm, field));
        }
        if (harness) {
            tools.add(tool("read_previous_analysis", "读取已经保存的视觉报告、诊断和待审批工作流。",
                    reads.previousAnalysis(),
                    text("analysisRunId", "视觉分析编号", 128), text("diagnosisId", "诊断编号", 128),
                    text("workflowRunId", "审批工作流编号", 128)));
        } else if (maturityService != null) {
            String currentReport = reads.currentReport();
            tools.add(tool("read_previous_visual_analysis", "按报告 ID 查询已授权的视觉分析摘要，结论只代表当时所见。",
                    args -> {
                        String selected = args.text("runId") == null ? currentReport : args.text("runId");
                        if (selected == null || selected.isBlank()) return ToolReply.error("RUN_REQUIRED");
                        Map<String, Object> report = maturityService.run(selected, actor);
                        ToolScope scope = guard.authorize(active, null, null, false, actor);
                        if (scope.farmId() != null && !scope.farmId().toString().equals(String.valueOf(report.get("farmId")))) {
                            return ToolReply.error("SCOPE_UNAVAILABLE");
                        }
                        Map<String, Object> summary = new LinkedHashMap<>();
                        for (String key : List.of("runId", "farmId", "kind", "mode", "observedAt", "status", "summary")) {
                            Object value = report.get(key);
                            if (value != null) summary.put(key, truncate(String.valueOf(value), 600));
                        }
                        return ToolReply.result(summary);
                    }, runId));
        }
        if (!harness && agentRuntime != null) {
            tools.add(tool("read_workflow_status", "按运行编号查询已授权农事工作流及人工审批状态。",
                    args -> {
                        String selected = args.text("runId") == null ? active.getRunId() : args.text("runId");
                        if (selected == null || selected.isBlank()) return ToolReply.error("RUN_REQUIRED");
                        AgentRun run = agentRuntime.require(selected, actor);
                        ToolScope scope = guard.authorize(active, null, null, false, actor);
                        if (scope.farmId() != null && (run.getContext() == null || !scope.farmId().toString().equals(run.getContext().getFarmId()))) {
                            return ToolReply.error("SCOPE_UNAVAILABLE");
                        }
                        return ToolReply.result(Map.of("runId", run.getRunId(), "status", run.getStatus(),
                                "approvalState", run.getApprovalState()));
                    }, runId));
        }
        if (drafting) {
            if (harness) tools.add(AgriculturalTaskDraftTool.register(guard, active, actor, reads.evidence()));
            else tools.add(tool("propose_task_draft", "提供当前地块的待确认草稿参数。此工具只验证并返回候选。",
                    args -> {
                        LocalDate date = args.date("scheduledFor");
                        if (date != null && date.isBefore(LocalDate.now(AgriculturalWeatherAdvisor.FARM_ZONE))) return ToolReply.error("DATE_IN_PAST");
                        return ToolReply.result(new AgentRuntime.TaskDraft(args.text("title"), args.text("detail"), date == null ? null : date.toString()));
                    }, requiredText("title", "简洁的农事任务标题", 120), requiredText("detail", "拟执行操作与前置条件", 1200),
                    text("scheduledFor", "仅在用户指定时提供日期，YYYY-MM-DD", 10)));
        }
        return tools;
    }

    private static CopilotStableContext context(CopilotSecurityGuard.ToolScope scope) {
        return CopilotStableContext.builder().farmId(scope.farmId() == null ? null : scope.farmId().toString())
                .fieldId(scope.fieldId()).build();
    }

    private static String truncate(String value, int limit) {
        return value.substring(0, Math.min(limit, value.length()));
    }

    static List<ReadTool> workspaceTools(FarmFieldService fields, Long actor, CopilotPreferenceTool preferences) {
        var tools = new ArrayList<ReadTool>();
        if (fields != null) tools.add(tool("read_farm_directory", "查询当前用户有权访问的全部农场。优先用于名下农场、果园数量或目录。",
                args -> {
                    var farms = fields.accessibleFarms(actor);
                    return new ToolReply(Map.of("status", "READY", "farms", farms, "count", farms.size()),
                            Map.of("componentType", "FarmDirectoryCard", "title", "农场列表", "data", Map.of("farms", farms),
                                    "blockKey", "farm-directory"), false);
                }));
        tools.add(tool("navigate_workspace", "用户想打开工作台页面时提供入口。只允许下列目的地。",
                args -> {
                    String path = args.text("route");
                    String title = CopilotWorkspaceRoutes.title(path);
                    if (title == null) return ToolReply.error("NAVIGATION_UNAVAILABLE");
                    return new ToolReply(Map.of("status", "READY", "route", path, "destination", title),
                            Map.of("componentType", "WorkspaceNavigationCard", "title", title, "data", Map.of("route", path),
                                    "blockKey", "navigation:" + path.replace('/', '-')), false);
                }, enumeration("route", "农事任务、诊断、分析、知识、地图或总览", true,
                        CopilotWorkspaceRoutes.PATHS.toArray(String[]::new))));
        if (preferences != null) tools.add(tool("manage_user_preference",
                "查询、保存或忘掉长期偏好。写入和撤销只接受用户本轮明确授权，偏好内容及撤销目标由后端核对原话。",
                preferences::execute,
                enumeration("operation", "LIST 查询，SAVE 保存，FORGET 撤销", true, "LIST", "SAVE", "FORGET")));
        return List.copyOf(tools);
    }

    static ReadTool sessionDocumentTool(com.mei.zhgy.service.docupload.UserDocumentIngestionService docs,
                                        Long actor, String sessionId) {
        return tool(
                "search_session_document",
                "检索当前对话中上传的临时文档（SESSION_ONLY，非农事或用户指定仅本次会话问答的附件），返回文本切片、表格与关联图表。仅对当前会话有效，不会触碰农业知识图谱。",
                args -> {
                    String q = args.text("query");
                    Integer topK = args.integer("topK");
                    return ToolReply.result(docs.searchSessionDocuments(actor, sessionId, q == null ? "" : q, topK == null ? 5 : topK));
                },
                text("query", "要在当前会话文档中检索的关键词或问题；留空返回文档前部摘要段落", 240),
                integer("topK", "返回切片条数（1-8）", 1, 8)
        );
    }

    static ReadTool inspectDocumentMediaTool(com.mei.zhgy.service.docupload.UserDocumentIngestionService docs,
                                             Long actor, String sessionId) {
        final java.util.concurrent.atomic.AtomicInteger turnInspectCount = new java.util.concurrent.atomic.AtomicInteger(0);
        final int maxInspectPerTurn = 3;
        return tool(
                "inspect_document_media",
                "【前置约束：必须先调用 search_multimodal_knowledge 或 search_session_document，从返回结果中获取真实有效的 mediaId（格式 med-xxxx）后方可调用本工具；严禁在检索前凭空调用或编造 mediaId。】对已召回的用户文档配图、统计折线图/柱状图或复杂表格截图执行按需二次看图精答（查看虚线数值、颜色、角落标注或病斑特写；单轮最多调用 3 次，图片自动限制 ≤1280px）。仅在已有描述或结构化数据不足以回答视觉细节追问时调用。",
                true,
                args -> {
                    int used = turnInspectCount.incrementAndGet();
                    if (used > maxInspectPerTurn) {
                        return ToolReply.result(Map.of(
                                "status", "BUDGET_EXCEEDED",
                                "maxPerTurn", maxInspectPerTurn,
                                "message", "本轮按需二次看图已达上限（3 张），请基于已召回的图文描述与结构化数据直接作答。"
                        ));
                    }
                    return ToolReply.result(docs.inspectMediaUnit(actor, sessionId, args.text("mediaId"), args.text("visualQuestion")));
                },
                requiredText("mediaId", "必须取自检索结果中真实返回的 mediaId（如 med-xxxx），严禁在检索前凭空传入", 96),
                requiredText("visualQuestion", "针对该图的具体视觉细节问题（如：红色虚线在5月中旬对应的数值是多少？）", 400)
        );
    }

    static ReadTool memoryProposal(java.util.function.Function<CopilotToolArguments, ToolReply> handler) {
        return tool("propose_memory_update",
                "将用户本轮明确披露的果园属性或农场/个人约束（如采收日期、品种、树龄、认证、水源禁忌等）提议为长期记忆，须用户确认。未绑定地块时可传 scope=FARM 或 USER；同一轮内若返回 SESSION_PREMISE_ONLY 或校验未通过，严禁重复重试（未写入长期数据库仅表示暂不存档，绝不否定用户在当前对话中已明确陈述的前提）。",
                handler,
                enumeration("scope", "资料归属（未绑定地块时传 FARM 或 USER）", true, "FARM", "FIELD", "USER"),
                enumeration("key", "资料类型", true, "plum_variety", "tree_age_years", "elevation_band",
                        "irrigation_facility", "quality_certification", "historical_high_risk_pests",
                        "last_spray_event", "expected_harvest_window", "soil_type",
                        "variety", "tree_age", "elevation", "certification", "irrigation",
                        "last_spray", "harvest_window"),
                requiredText("value", "用户原话中已明确给出的值", 200),
                text("displayText", "可读说明，服务端使用固定模板", 200));
    }

    public List<ReadTool> tools(CopilotStableContext active, Long actor, String crop, String question, List<String> attachments, boolean presentationEnabled) {
        return tools(active, actor, crop, question, attachments, presentationEnabled, new AgriculturalEvidenceLedger());
    }

    public List<ReadTool> tools(CopilotStableContext active, Long actor, String crop, String question, List<String> attachments,
                                boolean presentationEnabled, AgriculturalEvidenceLedger evidence) {
        var latestObservation = new java.util.concurrent.atomic.AtomicReference<com.mei.zhgy.service.rag.VisualObservation>();
        var farmId = integer("farmId", "授权农场编号", 1, Integer.MAX_VALUE);
        var fieldId = text("fieldId", "当前授权农场内的地块 ID 或名称", 128);
        List<ReadTool> tools = new ArrayList<>();
        tools.add(tool("query_operations_tasks", "查询当前农场的任务、排期及执行反馈。",
                args -> {
                    var scope = guard.authorize(active, args.integer("farmId"), args.text("fieldId"), false, actor);
                    if (scope.farmId() == null) return ToolReply.error("FARM_REQUIRED");
                    LocalDate from = args.date("from"), to = args.date("to");
                    if (from != null && to != null && from.isAfter(to)) {
                        return invalid("to", args.get("to"), List.of(), "结束日期不得早于开始日期");
                    }
                    String view = args.text("view") == null ? "tasks" : args.text("view");
                    String status = args.text("status");
                    Map<String, Object> response = tasks.view(scope.farmId(), scope.fieldId(), args.text("from"), args.text("to"), view, status, actor);
                    var criteria = data("farmId", scope.farmId(), "fieldId", scope.fieldId(), "from", args.text("from"),
                            "to", args.text("to"), "taskView", view, "taskFilter", status);
                    var items = response.get("items") instanceof List<?> values ? values : List.of();
                    var summary = items.stream().limit(12).filter(Map.class::isInstance).map(Map.class::cast)
                            .map(item -> data("taskId", item.get("taskId"), "title", item.get("title"), "fieldName", item.get("fieldName"),
                                    "status", item.get("status"), "scheduledFor", item.get("scheduledFor"))).toList();
                    return new ToolReply(data("status", "READY", "items", summary, "counts", response.get("counts"),
                            "farmId", scope.farmId(), "fieldId", scope.fieldId(), "criteria", criteria,
                            "truncated", items.size() > summary.size() || Boolean.TRUE.equals(response.get("truncated")), "uiBlockEmitted", presentationEnabled),
                            presentationEnabled ? data("componentType", "OperationsQueryCard", "title", "农事任务", "data", criteria) : null, false);
                }, farmId, fieldId, text("from", "开始日期 YYYY-MM-DD", 10), text("to", "结束日期 YYYY-MM-DD", 10),
                enumeration("status", "任务状态", false, "active", "pending", "in-progress", "completed"),
                enumeration("view", "返回任务或历史记录", false, "tasks", "calendar", "records")));
        tools.add(tool("lookup_reference_atlas", "查询经过登记的病虫害及物候图鉴。",
                args -> {
                    if (active != null && active.getFieldId() != null && !crops.resolve(crop).ready()) {
                        return ToolReply.error("UNKNOWN_CROP");
                    }
                    String selectedCrop = args.text("crop") == null ? crop : args.text("crop");
                    var resolved = crops.resolve(selectedCrop);
                    if (!resolved.ready()) return ToolReply.error("CROP_REQUIRED");
                    String stage = args.text("growthStage");
                    if (stage != null) {
                        var resolvedStage = phenology.resolveStage(resolved.code(), stage);
                        if (resolvedStage == null) return ToolReply.error("UNKNOWN_GROWTH_STAGE");
                        stage = resolvedStage.code();
                    }
                    String key = args.text("diseaseOrPest");
                    var found = atlas.forChatResult(key == null ? stage == null ? question : args.text("growthStage") + " 物候期参考图" : key,
                            resolved.code(), stage);
                    var images = found.images().stream().limit(8).toList();
                    Map<String, Object> comparison = new LinkedHashMap<>();
                    comparison.put("siteImages", siteImages(attachments));
                    var observation = latestObservation.get();
                    if (observation != null) comparison.put("differentialFeatures", observation.visibleSymptoms().stream()
                            .map(symptom -> Map.of("label", symptom, "present", Boolean.TRUE.equals(observation.imageClear()))).toList());
                    if ("plum".equals(resolved.code()) && key != null) {
                        comparison.put("diagnosisLabel", key);
                        comparison.put("phi", Map.of("warning", "施用前需核对登记标签、适用靶标和采收安全间隔期。"));
                        if (structuredAgronomy != null) {
                            var advice = structuredAgronomy.assessPlumDefense(new PlumDefenseKnowledgeService.AssessmentRequest(
                                    key, null, LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")), null, null, null));
                            advice.rows().stream().filter(row -> row.kind() != PlumDefenseKnowledgeService.MeasureKind.CHEMICAL_LABEL
                                    && row.gateStatus() == PlumDefenseKnowledgeService.GateStatus.ELIGIBLE).findFirst()
                                    .ifPresent(row -> comparison.put("recommendation", Map.of("title", "田间处置建议", "detail", row.guidance())));
                        }
                    }
                    return new ToolReply(data("status", found.status(), "count", images.size(), "items", images,
                            "uiBlockEmitted", presentationEnabled && !images.isEmpty()),
                            presentationEnabled && !images.isEmpty() ? data("componentType", "PestComparisonCard",
                                    "title", key == null ? "物候图鉴" : "病虫害对照图鉴",
                                    "data", data("atlasFigures", images, "pestComparison", comparison)) : null, false);
                }, text("diseaseOrPest", "病虫害名称", 80), text("growthStage", "物候阶段", 64), text("crop", "作物名称或标准代码", 64)));
        tools.add(tool("search_historical_cases", "按症状查找当前农场已由专家复核的病例。有现场图时同时支持相似图检索。",
                true, args -> {
                    var scope = guard.authorize(active, null, args.text("fieldId"), args.text("fieldId") != null, actor);
                    if (!attachments.isEmpty() && args.text("growthStage") == null) {
                        var visualMatches = history.search(attachments, args.integer("topK"));
                        if ("READY".equals(visualMatches.status()) || reviewedCases == null) return ToolReply.result(visualMatches.asMap());
                    }
                    if (reviewedCases == null) return ToolReply.error("HISTORICAL_TEXT_RETRIEVAL_UNAVAILABLE");
                    if (scope.farmId() == null) return ToolReply.error("FARM_REQUIRED");
                    Integer topK = args.integer("topK");
                    String stage = args.text("growthStage");
                    if (stage != null && crop != null) {
                        var knownCrop = crops.resolve(crop);
                        var canonical = knownCrop.ready() ? phenology.resolveStage(knownCrop.code(), stage) : null;
                        if (canonical != null) stage = canonical.code();
                    }
                    var items = reviewedCases.search(actor, scope.farmId(), scope.fieldId(), stage,
                            args.text("symptomQuery"), topK == null ? 3 : topK);
                    return ToolReply.result(data("status", items.isEmpty() ? "EMPTY" : "READY", "farmId", scope.farmId(),
                            "fieldId", scope.fieldId(), "source", "OWNER_EXPERT_REVIEW", "items", items));
                }, requiredText("symptomQuery", "症状或病虫名称", 800),
                fieldId, text("growthStage", "物候阶段提示", 64), integer("topK", "结果数", 1, 10)));
        tools.add(tool("analyze_uploaded_images", "分析本轮上传图片，返回结构化田间观测。",
                true, args -> {
                    var scope = guard.authorize(active, null, args.text("fieldId"), true, actor);
                    List<String> photos = args.strings("imageUrls");
                    if (photos.isEmpty()) photos = attachments;
                    if (photos.isEmpty()) return ToolReply.error("IMAGE_REQUIRED");
                    if (!attachments.containsAll(photos)) return ToolReply.error("SCOPE_UNAVAILABLE");
                    if ("DISEASE".equals(args.text("focus"))) {
                        var input = new DiagnosisAnalyzeRequest();
                        input.setFarmId(scope.farmId()); input.setFieldId(scope.fieldId());
                        input.setQuery(question); input.setImageUrls(photos);
                        if (scope.fieldId() != null) fields.applyToDiagnosisRequest(input, actor);
                        var observations = visual.retrieve(input).stream().limit(8).toList();
                        var visualFact = observations.stream().filter(item -> item.getMetadata() != null)
                                .map(item -> item.getMetadata().get("visualObservation"))
                                .filter(com.mei.zhgy.service.rag.VisualObservation.class::isInstance)
                                .map(com.mei.zhgy.service.rag.VisualObservation.class::cast).findFirst().orElse(null);
                        var matches = observations.stream().filter(item -> item.getMetadata() != null
                                        && "VISUAL_SIMILARITY".equals(item.getMetadata().get("retrievalType")))
                                .map(item -> data("assetId", item.getMetadata().get("assetId"),
                                        "similarity", item.getMetadata().get("similarity"))).toList();
                        var output = data("status", observations.isEmpty() ? "NO_VALID_OBSERVATIONS" : "READY", "observations", observations,
                                "farmId", scope.farmId(), "fieldId", scope.fieldId(), "clipMatches", matches);
                        if (visualFact != null) {
                            latestObservation.set(visualFact);
                            output.putAll(data("subject", visualFact.subject(), "visibleSymptoms", visualFact.visibleSymptoms(),
                                    "imageClear", visualFact.imageClear(), "observedPhenologyStage", visualFact.observedPhenologyStage(),
                                    "missingViews", visualFact.missingViews(), "uncertainty", visualFact.uncertainty()));
                        }
                        return ToolReply.result(output);
                    }
                    return inspection(scope, actor, List.of(), photos, args.text("focus"), "IMAGE", presentationEnabled, ignored -> {});
                }, strings("imageUrls", "本轮已授权的图片引用", 8),
                enumeration("focus", "关注的分析维度", true, "DISEASE", "MATURITY", "PHENOLOGY", "GROWTH"), fieldId));
        tools.add(progressTool("inspect_camera_maturity", "立即检查一次指定摄像头、地块或全农场的当前画面，生成视觉报告；整园果实成熟分布用 FARM。",
                (args, progress) -> {
                    String mode = args.text("scope");
                    var scope = guard.authorize(active, null, args.text("fieldId"), "FIELD".equals(mode), actor);
                    var cameraIds = args.strings("cameraIds");
                    if ("CAMERA".equals(mode) && cameraIds.isEmpty()) return ToolReply.error("CAMERA_REQUIRED");
                    if ("FIELD".equals(mode) && scope.fieldId() == null) return ToolReply.error("FIELD_REQUIRED");
                    return inspection(scope, actor, cameraIds, List.of(), args.text("kind"), mode, presentationEnabled, progress);
                }, enumeration("scope", "检查范围", true, "CAMERA", "FIELD", "FARM"), strings("cameraIds", "选定设备 ID", 12),
                fieldId, enumeration("kind", "分析维度，默认成熟度", false, "MATURITY", "PHENOLOGY", "GROWTH")));
        if (agronomyOntology != null) {
            tools.add(tool(
                    "query_agronomy_ontology",
                    "查询巫山脆李农艺本体知识图谱（系统只读基座 + 当前用户农事文档个人叠加层：物候期↔病虫害↔农事措施↔肥药配方及文档配图），获取因果关系与原文依据，并在对话框中以交互式动态知识图谱卡片展示。",
                    args -> {
                        String entity = args.text("entity");
                        Map<String, Object> graph = agronomyOntology.buildOntologyGraph(null, actor);
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> nodes = (List<Map<String, Object>>) graph.getOrDefault("nodes", List.of());
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> edges = (List<Map<String, Object>>) graph.getOrDefault("edges", List.of());
                        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
                        for (Map<String, Object> n : nodes) byId.put(String.valueOf(n.get("id")), n);

                        String q = entity == null ? "" : entity.trim();
                        boolean showOverview = q.isEmpty() || q.contains("知识图谱") || q.contains("全部") || q.equals("脆李") || q.equals("巫山脆李");
                        List<Map<String, Object>> matchedNodes = new ArrayList<>();
                        java.util.Set<String> matchedIds = new java.util.LinkedHashSet<>();
                        for (Map<String, Object> n : nodes) {
                            String label = String.valueOf(n.getOrDefault("label", ""));
                            String cat = String.valueOf(n.getOrDefault("category", ""));
                            if (showOverview || label.contains(q) || q.contains(label) || cat.equalsIgnoreCase(q)) {
                                matchedNodes.add(n);
                                matchedIds.add(String.valueOf(n.get("id")));
                            }
                        }
                        // Fallback to top connected nodes if specific entity had no exact match so user still gets a helpful overview graph
                        if (matchedNodes.isEmpty() && !nodes.isEmpty()) {
                            for (int i = 0; i < Math.min(8, nodes.size()); i++) {
                                Map<String, Object> n = nodes.get(i);
                                matchedNodes.add(n);
                                matchedIds.add(String.valueOf(n.get("id")));
                            }
                        }

                        // Build 1-hop interactive subgraph (up to 16 nodes, 26 edges) for crisp visual layout
                        java.util.Set<String> subgraphIds = new java.util.LinkedHashSet<>();
                        for (String id : matchedIds) {
                            subgraphIds.add(id);
                            if (subgraphIds.size() >= 10) break;
                        }
                        List<Map<String, Object>> graphEdges = new ArrayList<>();
                        List<Map<String, Object>> relations = new ArrayList<>();
                        for (Map<String, Object> e : edges) {
                            String s = String.valueOf(e.get("source"));
                            String t = String.valueOf(e.get("target"));
                            if (matchedIds.contains(s) || matchedIds.contains(t)) {
                                if (subgraphIds.size() < 16) {
                                    subgraphIds.add(s);
                                    subgraphIds.add(t);
                                }
                                if (subgraphIds.contains(s) && subgraphIds.contains(t)) {
                                    Map<String, Object> sn = byId.get(s);
                                    Map<String, Object> tn = byId.get(t);
                                    if (graphEdges.size() < 26) {
                                        graphEdges.add(data(
                                                "id", String.valueOf(e.getOrDefault("id", "e-" + graphEdges.size())),
                                                "source", s,
                                                "target", t,
                                                "label", e.get("label"),
                                                "weight", e.get("weight"),
                                                "scope", e.getOrDefault("scope", "SYSTEM")
                                        ));
                                    }
                                    if (relations.size() < 16) {
                                        relations.add(data(
                                                "from", sn == null ? s : sn.get("label"),
                                                "relation", e.get("label"),
                                                "to", tn == null ? t : tn.get("label"),
                                                "scope", e.getOrDefault("scope", "SYSTEM")
                                        ));
                                    }
                                }
                            }
                        }

                        List<Map<String, Object>> graphNodes = new ArrayList<>();
                        for (String id : subgraphIds) {
                            Map<String, Object> n = byId.get(id);
                            if (n == null) continue;
                            Map<?, ?> meta = n.get("metadata") instanceof Map<?, ?> m ? m : Map.of();
                            graphNodes.add(data(
                                    "id", id,
                                    "label", n.get("label"),
                                    "category", n.get("category"),
                                    "scope", n.getOrDefault("scope", "SYSTEM"),
                                    "summary", n.get("summary"),
                                    "chunkCount", n.get("chunkCount"),
                                    "excerpt", meta.get("excerpt"),
                                    "overlayExcerpt", meta.get("overlayExcerpt"),
                                    "sourceDocuments", meta.get("sourceDocuments"),
                                    "overlaySourceDocuments", meta.get("overlaySourceDocuments"),
                                    "overlayMedia", meta.get("overlayMedia"),
                                    "matched", matchedIds.contains(id)
                            ));
                        }

                        boolean emitGraph = presentationEnabled && !graphNodes.isEmpty();
                        Map<String, Object> uiBlock = emitGraph ? data(
                                "componentType", "AgronomyOntologyGraphCard",
                                "title", showOverview ? "巫山脆李农艺本体知识图谱" : "农艺知识图谱 · " + q,
                                "summary", "已关联 " + graphNodes.size() + " 个农艺实体与 " + graphEdges.size() + " 条因果关系，点击节点可查看原文依据",
                                "blockKey", "ontology-graph:" + (showOverview ? "overview" : q),
                                "status", "ready",
                                "data", data(
                                        "queryEntity", q,
                                        "ontologyGraph", data(
                                                "queryEntity", q,
                                                "nodes", graphNodes,
                                                "edges", graphEdges
                                        )
                                )
                        ) : null;

                        return new ToolReply(
                                ToolPayloadBudgeter.budgetOntologyResponse(q, graphNodes, relations, emitGraph),
                                uiBlock, false);
                    },
                    text("entity", "要查询的脆李病虫害、物候期、农事措施或药剂名称（如：褐腐病、细菌性穿孔病、冬季清园；留空或填“脆李”返回核心总图）", 64)
            ));
        }
        if (farmCameraService != null) {
            tools.add(tool(
                    "view_farm_cameras",
                    "调取授权果园的摄像头列表与实时画面预览卡片（支持全园24路摄像头切换、按地块或名称/编号定位摄像头并查看实时流或抓拍）。当用户要求“打开摄像头”“看看实时画面”“调出某号摄像头”时优先调用本工具。",
                    args -> {
                        var scope = guard.authorize(active, args.integer("farmId"), args.text("fieldId"), false, actor);
                        if (scope.farmId() == null) return ToolReply.error("FARM_REQUIRED");
                        var allCameras = farmCameraService.list(scope.farmId(), actor);
                        if (allCameras == null) allCameras = List.of();
                        String query = args.text("cameraQuery");
                        String q = query == null ? "" : query.trim().toLowerCase(java.util.Locale.ROOT);
                        String selectedFieldId = scope.fieldId();

                        List<com.mei.zhgy.service.camera.FarmCamera> filtered = allCameras.stream().filter(cam -> {
                            if (selectedFieldId != null && !selectedFieldId.equalsIgnoreCase(cam.fieldId())) return false;
                            if (q.isEmpty()) return true;
                            return (cam.name() != null && cam.name().toLowerCase(java.util.Locale.ROOT).contains(q))
                                    || (cam.serial() != null && cam.serial().toLowerCase(java.util.Locale.ROOT).contains(q))
                                    || (cam.cameraId() != null && cam.cameraId().toLowerCase(java.util.Locale.ROOT).contains(q))
                                    || (cam.fieldName() != null && cam.fieldName().toLowerCase(java.util.Locale.ROOT).contains(q));
                        }).toList();
                        List<com.mei.zhgy.service.camera.FarmCamera> displayList = filtered.isEmpty() ? allCameras : filtered;
                        com.mei.zhgy.service.camera.FarmCamera primary = displayList.isEmpty() ? null : displayList.get(0);

                        List<Map<String, Object>> cameraItems = displayList.stream().limit(24).map(cam -> data(
                                "cameraId", cam.cameraId(),
                                "serial", cam.serial(),
                                "name", cam.name(),
                                "fieldId", cam.fieldId(),
                                "fieldName", cam.fieldName(),
                                "longitude", cam.longitude(),
                                "latitude", cam.latitude(),
                                "status", cam.status()
                        )).toList();

                        boolean emitCard = presentationEnabled && !cameraItems.isEmpty();
                        Map<String, Object> uiBlock = emitCard ? data(
                                "componentType", "CameraMonitorCard",
                                "title", "田间实时监控摄像头（" + cameraItems.size() + " 路）",
                                "summary", "已加载 " + cameraItems.size() + " 路授权监控点位，支持切换镜头、实时视频预览与单帧抓拍",
                                "blockKey", "camera-monitor:" + scope.farmId() + ":" + (primary == null ? "all" : primary.cameraId()),
                                "status", "ready",
                                "data", data(
                                        "farmId", scope.farmId(),
                                        "fieldId", selectedFieldId,
                                        "cameraId", primary == null ? null : primary.cameraId(),
                                        "cameras", cameraItems
                                )
                        ) : null;

                        return new ToolReply(data(
                                "status", cameraItems.isEmpty() ? "EMPTY" : "READY",
                                "farmId", scope.farmId(),
                                "fieldId", selectedFieldId,
                                "cameraCount", cameraItems.size(),
                                "activeCamera", primary == null ? null : data("cameraId", primary.cameraId(), "serial", primary.serial(), "name", primary.name(), "fieldName", primary.fieldName()),
                                "cameras", cameraItems.size() > 8 ? cameraItems.subList(0, 8) : cameraItems,
                                "uiBlockEmitted", emitCard
                        ), uiBlock, false);
                    },
                    farmId,
                    fieldId,
                    text("cameraQuery", "可选的摄像头名称、编号或序列号关键词（如 1号、南坡、L-01）", 64)
            ));
        }
        if (operationsTaskService != null) {
            tools.add(tool(
                    "create_operations_task",
                    "在农事任务日历中新增一项未来农事计划（标题保持 6~16 字统一规范格式；若用户未指定提醒时间则默认计划当天 08:00 到期主动提醒）。适用于用户在主对话或「农事日程提醒」会话中明确要求新建/添加未来农事计划时。",
                    args -> {
                        var scope = guard.authorize(active, args.integer("farmId"), args.text("fieldId"), false, actor);
                        if (scope.farmId() == null) return ToolReply.error("FARM_REQUIRED");
                        String targetFieldId = scope.fieldId();
                        if (targetFieldId == null) {
                            var authorizedFields = fields.list(scope.farmId(), actor);
                            if (authorizedFields != null && !authorizedFields.isEmpty()) {
                                targetFieldId = authorizedFields.get(0).getFieldId();
                            }
                        }
                        if (targetFieldId == null) return ToolReply.error("FIELD_REQUIRED");
                        LocalDate date = args.date("scheduledFor");
                        String scheduledFor = date == null ? LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).toString() : date.toString();
                        String title = args.text("title");
                        String detail = args.text("detail");
                        String remindAt = args.text("remindAt");
                        String priority = args.text("priority");
                        Map<String, Object> created = operationsTaskService.createDirectTask(
                                new com.mei.zhgy.service.operations.OperationsTaskService.DirectTaskCommand(
                                        actor, targetFieldId, title, detail, priority, scheduledFor, remindAt, true, "agent"));
                        var calData = data("farmId", scope.farmId(), "fieldId", targetFieldId,
                                "from", scheduledFor, "to", scheduledFor, "taskView", "calendar");
                        Map<String, Object> uiBlock = presentationEnabled ? data(
                                "componentType", "OperationsQueryCard",
                                "title", "已新增农事计划 · " + created.get("title"),
                                "summary", "已加入农事日历（" + scheduledFor + "），提醒时间：" + created.get("remindAt"),
                                "blockKey", "ops-calendar:created:" + created.get("taskId"),
                                "status", "ready",
                                "data", calData
                        ) : null;
                        return new ToolReply(data(
                                "status", "READY",
                                "summary", "已新增「" + created.get("title") + "」（" + scheduledFor + "，提醒 " + created.get("remindAt") + "）",
                                "task", created,
                                "uiBlockEmitted", presentationEnabled
                        ), uiBlock, false);
                    },
                    farmId,
                    fieldId,
                    requiredText("title", "简洁规范的日历短标题（6~16字，如：L-01 石硫合剂清园）", 60),
                    requiredText("detail", "排版清晰的作业内容与要点说明", 1200),
                    text("scheduledFor", "计划日期 YYYY-MM-DD，默认当天", 10),
                    text("remindAt", "提醒时间（YYYY-MM-DD HH:mm 或 HH:mm；用户未指定时留空，系统默认当天 08:00）", 20),
                    enumeration("priority", "优先级", false, "HIGH", "MEDIUM", "LOW")
            ));
            tools.add(tool(
                    "update_operations_task",
                    "修改农事任务/计划的标题、说明、计划日期、提醒时间、优先级，或推进状态（开始执行 START / 标记完成 COMPLETE / 取消 CANCEL）。可通过 taskId 或 matchTitle 匹配任务。",
                    args -> {
                        var scope = guard.authorize(active, args.integer("farmId"), args.text("fieldId"), false, actor);
                        String taskId = resolveOwnedTaskId(operationsTaskService, actor, args.text("taskId"), args.text("matchTitle"));
                        if (taskId == null) return ToolReply.error("TASK_NOT_FOUND");
                        String action = args.text("action");
                        Map<String, Object> updated;
                        if (args.text("title") != null || args.text("detail") != null || args.text("scheduledFor") != null
                                || args.text("remindAt") != null || args.text("priority") != null || args.get("remindEnabled") != null) {
                            Boolean remindOn = args.get("remindEnabled") == null ? null : args.bool("remindEnabled", true);
                            updated = operationsTaskService.updateTaskDetails(taskId,
                                    new com.mei.zhgy.service.operations.OperationsTaskService.UpdateTaskCommand(
                                            args.text("title"), args.text("detail"), scope.fieldId(), args.text("priority"),
                                            args.text("scheduledFor"), args.text("remindAt"), remindOn, null), actor);
                        } else {
                            updated = operationsTaskService.getTask(taskId, actor);
                        }
                        if ("START".equalsIgnoreCase(action)) {
                            updated = operationsTaskService.startTask(taskId, actor);
                        } else if ("COMPLETE".equalsIgnoreCase(action)) {
                            String curStatus = String.valueOf(updated.getOrDefault("status", "OPEN"));
                            if ("OPEN".equalsIgnoreCase(curStatus) || "ASSIGNED".equalsIgnoreCase(curStatus)) {
                                operationsTaskService.startTask(taskId, actor);
                            }
                            String sum = args.text("completionSummary") != null ? args.text("completionSummary") : "已通过 Agent 对话确认完成";
                            Map<String, Object> comp = operationsTaskService.completeTask(taskId, sum, null, null, actor);
                            updated = comp.get("task") instanceof Map<?, ?> t ? (Map<String, Object>) t : updated;
                        } else if ("CANCEL".equalsIgnoreCase(action)) {
                            String reason = args.text("cancelReason") != null ? args.text("cancelReason") : "用户通过 Agent 对话取消";
                            updated = operationsTaskService.cancelTask(taskId, reason, actor);
                        }
                        Integer resolvedFarm = scope.farmId() != null ? scope.farmId() : 7;
                        String sched = updated.get("scheduledFor") == null ? null : String.valueOf(updated.get("scheduledFor"));
                        var calData = data("farmId", resolvedFarm, "from", sched, "to", sched, "taskView", "calendar");
                        Map<String, Object> uiBlock = presentationEnabled ? data(
                                "componentType", "OperationsQueryCard",
                                "title", "已更新农事计划 · " + updated.get("title"),
                                "summary", "最新状态：" + updated.get("status") + (sched != null ? " · 排期：" + sched : ""),
                                "blockKey", "ops-calendar:updated:" + taskId,
                                "status", "ready",
                                "data", calData
                        ) : null;
                        return new ToolReply(data(
                                "status", "READY",
                                "summary", "已更新「" + updated.get("title") + "」（状态 " + updated.get("status") + (sched != null ? "，" + sched : "") + "）",
                                "task", updated,
                                "uiBlockEmitted", presentationEnabled
                        ), uiBlock, false);
                    },
                    farmId,
                    fieldId,
                    text("taskId", "任务 ID（若已知）", 100),
                    text("matchTitle", "任务标题关键词（若未知 taskId 时按名称匹配）", 80),
                    text("title", "新标题", 80),
                    text("detail", "新的作业说明", 1200),
                    text("scheduledFor", "新的计划日期 YYYY-MM-DD", 10),
                    text("remindAt", "新的提醒时间 YYYY-MM-DD HH:mm 或 HH:mm", 20),
                    bool("remindEnabled", "是否开启到期提醒"),
                    enumeration("priority", "优先级", false, "HIGH", "MEDIUM", "LOW"),
                    enumeration("action", "可选状态推进操作", false, "START", "COMPLETE", "CANCEL"),
                    text("completionSummary", "完成总结（action=COMPLETE 时）", 300),
                    text("cancelReason", "取消原因（action=CANCEL 时）", 200)
            ));
            tools.add(tool(
                    "delete_operations_task",
                    "删除一项农事任务/计划日志（支持按 taskId 或标题关键词 matchTitle 定位）。适用于用户明确要求删除某条计划时。",
                    args -> {
                        var scope = guard.authorize(active, args.integer("farmId"), null, false, actor);
                        String taskId = resolveOwnedTaskId(operationsTaskService, actor, args.text("taskId"), args.text("matchTitle"));
                        if (taskId == null) return ToolReply.error("TASK_NOT_FOUND");
                        Map<String, Object> deleted = operationsTaskService.deleteTask(taskId, actor);
                        Integer resolvedFarm = scope.farmId() != null ? scope.farmId() : 7;
                        var calData = data("farmId", resolvedFarm, "taskView", "calendar");
                        Map<String, Object> uiBlock = presentationEnabled ? data(
                                "componentType", "OperationsQueryCard",
                                "title", "已删除农事计划 · " + deleted.get("title"),
                                "summary", "该计划已从农事日历与台账中移除",
                                "blockKey", "ops-calendar:deleted:" + taskId,
                                "status", "ready",
                                "data", calData
                        ) : null;
                        return new ToolReply(data(
                                "status", "READY",
                                "summary", "已删除计划「" + deleted.get("title") + "」",
                                "deleted", deleted,
                                "uiBlockEmitted", presentationEnabled
                        ), uiBlock, false);
                    },
                    farmId,
                    text("taskId", "待删除任务 ID", 100),
                    text("matchTitle", "待删除任务标题关键词", 80)
            ));
        }
        if (multimodalKnowledge != null) {
            tools.add(tool(
                    "search_multimodal_knowledge",
                    "执行系统权威规范 + 用户农事叠加文档（USER_OVERLAY）三路并行检索（含作物硬隔离、系统保底槽位、图文图表融合、数字脚标溯源与跨源农艺冲突检测）。",
                    true,
                    args -> {
                        String q = args.text("query");
                        String cropArg = args.text("crop");
                        Integer topK = args.integer("topK");
                        String imgUrl = args.text("imageUrl");
                        if ((imgUrl == null || imgUrl.isBlank()) && attachments != null && !attachments.isEmpty() && args.bool("useUploadedImage", false)) {
                            imgUrl = attachments.get(0);
                        }
                        int requestedTopK = topK == null ? 6 : Math.max(1, Math.min(8, topK));
                        Map<String, Object> res = multimodalKnowledge.search(
                                actor, q, imgUrl, "ALL", 6, requestedTopK, true,
                                null, cropArg == null || cropArg.isBlank() ? "plum" : cropArg, 3200, 3, null);
                        return ToolReply.result(ToolPayloadBudgeter.budgetMultimodalKnowledge(res));
                    },
                    requiredText("query", "检索关键词（如：采收期 褐腐病 防治、石硫合剂 混配、降雨裂果折线图）", 400),
                    text("crop", "目标作物（默认 plum 脆李）", 64),
                    integer("topK", "返回依据条数（1-8）", 1, 12),
                    bool("useUploadedImage", "若本轮上传了图片并希望以图搜系统图鉴+个人农事文档图则设为 true"),
                    text("imageUrl", "可选的图片 URL", 512)
            ));
        }
        if (agronomyPolicyEngine != null) {
            tools.add(tool(
                    "evaluate_agronomy_policy",
                    "实时求值当前农场的农情预警规则（agri_signal_rule 高温/连阴雨/病斑阈值）与今日打药作业窗口。",
                    args -> {
                        var scope = guard.authorize(active, args.integer("farmId"), args.text("fieldId"), false, actor);
                        int targetFarm = scope.farmId() != null ? scope.farmId() : 7;
                        String cropArg = args.text("crop");
                        Map<String, Object> eval = agronomyPolicyEngine.evaluateFarmPolicy(targetFarm, cropArg != null ? cropArg : crop, actor);
                        return ToolReply.result(eval);
                    },
                    farmId,
                    fieldId,
                    text("crop", "作物名称（如 脆李）", 32)
            ));
        }
        if (tavilyWebSearch != null && tavilyWebSearch.isConfigured()) {
            tools.add(tool(
                    "web_search",
                    "按需联网检索最新公开网页信息（Tavily）。适用两种场景：(1) 用户明确要求搜索/上网查/查最新资料；(2) 用户未明说搜索，但你在推理或检索本地知识库后发现信息不足、存在不确定性，或问题涉及最新农业政策/补贴、市场价格行情、农药最新国家登记标准、近期区域病虫预警或本地未收录的外部通用农技时，应主动调用以补齐依据。查本园私有地块、天气、摄像头与已排任务时优先用本地工具，无需无故联网。",
                    args -> {
                        Map<String, Object> searchResult = tavilyWebSearch.search(
                                args.text("query"),
                                args.text("topic"),
                                args.integer("maxResults"),
                                args.integer("days")
                        );
                        return ToolReply.result(searchResult);
                    },
                    requiredText("query", "精确的中文或中英文检索关键词", 400),
                    enumeration("topic", "搜索类型：常规政策/技术用 general，近期新闻/最新行情/突发预警用 news", false, "general", "news"),
                    integer("maxResults", "返回网页结果条数，默认 4（最多 6 条，超出自动截断）", 1, 10),
                    integer("days", "仅在 topic=news 时有效，限定最近几天内的资讯（1-365）", 1, 365)
            ));
        }
        if (presentationEnabled) {
            tools.add(tool("monitor_farm_maturity", "在当前对话中限时重复观察整个农场实时画面，动态更新成熟度分布图。用于用户要求持续或定期更新时。",
                    args -> {
                        var scope = guard.authorize(active, args.integer("farmId"), null, false, actor);
                        if (scope.farmId() == null) return ToolReply.error("FARM_REQUIRED");
                        int duration = args.integer("durationSeconds") == null ? 120 : args.integer("durationSeconds");
                        int interval = args.integer("intervalSeconds") == null ? Math.min(30, duration / 2) : args.integer("intervalSeconds");
                        if (interval >= duration) return invalid("intervalSeconds", args.get("intervalSeconds"), List.of(), "刷新间隔必须短于观测时长");
                        return ToolReply.result(data("status", "MONITOR_PLANNED", "farmId", scope.farmId(),
                                "durationSeconds", duration, "intervalSeconds", interval));
                    }, farmId, integer("durationSeconds", "观测总时长，以秒为单位，10 至 600 秒，默认 120 秒", 10, 600),
                    integer("intervalSeconds", "希望多久刷新一次，以秒为单位，5 至 300 秒；省略时由系统选取", 5, 300)));
            var validator = new CopilotUiBlockValidator(evidence, guard, active, actor);
            tools.add(tool("render_ui_block", "展示经校验的对比矩阵、作业清单、风险、可信数据图表或澄清表单。",
                    validator::validate,
                    enumeration("componentType", "组件类型", true, "ComparisonMatrixCard", "ActionChecklistCard", "RiskAlertCard",
                            "EChartsAnalyticsCard", "ClarificationForm"),
                    requiredText("title", "标题", 80), text("summary", "摘要", 400),
                    object("props", "对比 options:[{label,conditions,cost,speed,advantages,disadvantages,phiDays?,draft?}]，清单 items:[{title,detail,priority:URGENT|ROUTINE|PREVENTIVE,prerequisites?,draft?}]，draft 为 {fieldId,title,detail,scheduledFor?}；图表用 chartKind 和工具给出的 series:[{label,points:[{label,value}]}]；澄清 fields:[{label}]，风险 items:[{label,value}]。", true),
                    strings("evidenceIds", "本轮已取得的证据编号", 16)));
        }
        return tools;
    }

    static List<Map<String, Object>> siteImages(List<String> attachments) {
        return attachments.stream().limit(6).map(url -> Map.<String, Object>of("imageUrl", url, "label", "现场观测")).toList();
    }

    private ToolReply inspection(CopilotSecurityGuard.ToolScope scope, Long actor, List<String> cameras, List<String> photos,
                                 String kind, String mode, boolean presentationEnabled, Consumer<ToolReply> progress) {
        if (scope.farmId() == null) return ToolReply.error("FARM_REQUIRED");
        String dimension = kind == null ? "MATURITY" : kind;
        String key = "inspection-" + UUID.randomUUID();
        String distributionKey = key + ":map";
        FarmMaturityService.ScanProgress[] latest = {new FarmMaturityService.ScanProgress(0, 0, 0, 0)};
        if (presentationEnabled) progress.accept(inspectionProgress(key, latest[0], "loading"));
        Map<String, Object> report;
        try {
            report = maturity.analyze(scope.farmId(), actor, cameras, scope.fieldId(), photos, dimension, mode, update -> {
                latest[0] = update;
                if (presentationEnabled) {
                    progress.accept(inspectionProgress(key, update, "loading"));
                    if (update.parcels() != null) progress.accept(new ToolReply(null,
                            data("componentType", "FarmMaturityCard", "title", "农场成熟度分布", "blockKey", distributionKey,
                                    "data", update.distribution(scope.farmId()), "status", "loading"), false));
                }
            });
        } catch (RuntimeException failed) {
            if (presentationEnabled) progress.accept(inspectionProgress(key, latest[0], "failed"));
            throw failed;
        }
        if (presentationEnabled) progress.accept(inspectionProgress(key, latest[0], "completed"));
        boolean farmMaturity = "MATURITY".equals(dimension) && "FARM".equals(mode);
        var block = data("runId", report.get("runId"), "farmId", scope.farmId(), "kind", dimension, "mode", mode);
        if (farmMaturity) block.putAll(report);
        var maturitySeries = "MATURITY".equals(dimension) ? maturitySeries(report.get("parcels")) : List.<Map<String, Object>>of();
        return new ToolReply(data("status", report.get("status"), "runId", report.get("runId"), "summary", report.get("summary"),
                "farmId", scope.farmId(), "fieldId", scope.fieldId(), "recommendations", report.get("recommendations"),
                "maturitySeries", maturitySeries, "uiBlockEmitted", presentationEnabled),
                presentationEnabled ? data("componentType", "FarmMaturityCard", "title", farmMaturity ? "农场成熟度分布" : "视觉分析", "data", block,
                        "blockKey", farmMaturity ? distributionKey : null,
                        "maturitySeries", maturitySeries,
                        "status", "NO_VALID_OBSERVATIONS".equals(report.get("status")) ? "unavailable" : "ready") : null, false);
    }

    private List<Map<String, Object>> maturitySeries(Object source) {
        if (!(source instanceof List<?> parcels)) return List.of();
        List<String> stages = List.of("UNRIPE", "TURNING", "RIPE", "OVER_RIPE", "MIXED");
        List<String> labels = List.of("未成熟", "转色", "成熟", "过熟", "混合");
        List<List<Map<String, Object>>> groups = new ArrayList<>();
        for (String stage : stages) groups.add(new ArrayList<>());
        for (Object value : parcels) {
            if (!(value instanceof Map<?, ?> parcel) || parcel.get("fieldId") == null
                    || !(parcel.get("name") instanceof String name)) continue;
            double[] values = new double[stages.size()];
            double total = 0;
            if (parcel.get("stageCounts") instanceof Map<?, ?> distribution) {
                for (int index = 0; index < stages.size(); index++) {
                    double share = number(distribution.get(stages.get(index)));
                    if (share > 0) { values[index] = share; total += share; }
                }
            }
            if (total <= 0 && parcel.get("observations") instanceof List<?> observations) {
                int count = 0;
                for (Object raw : observations) if (raw instanceof Map<?, ?> observation && "SUCCESS".equals(observation.get("status"))) {
                    int index = stages.indexOf(String.valueOf(observation.get("stage")));
                    if (index >= 0) { values[index] += 1; count++; }
                }
                if (count > 0) {
                    for (int index = 0; index < stages.size(); index++) values[index] = 100D * values[index] / count;
                    total = 100;
                }
            }
            if (total <= 0) continue;
            for (int index = 0; index < stages.size(); index++) {
                groups.get(index).add(Map.of("label", name, "value", values[index]));
            }
            if (groups.get(0).size() == 20) break;
        }
        if (groups.get(0).size() < 2) return List.of();
        List<Map<String, Object>> result = new ArrayList<>();
        for (int index = 0; index < labels.size(); index++) {
            result.add(CopilotUiBlockValidator.chartSeries("stacked-bar", labels.get(index), groups.get(index)));
        }
        return List.copyOf(result);
    }

    private ToolReply inspectionProgress(String key, FarmMaturityService.ScanProgress progress, String status) {
        return new ToolReply(null, data("componentType", "FarmInspectionProgress", "blockKey", key,
                "title", "农场巡检进度", "status", status, "data", data("total", progress.total(),
                        "processed", progress.processed(), "captured", progress.captured(), "valid", progress.valid(),
                        "samples", progress.samples())), false);
    }

    private static String resolveOwnedTaskId(com.mei.zhgy.service.operations.OperationsTaskService svc, Long actor,
                                             String explicitId, String matchTitle) {
        if (explicitId != null && !explicitId.isBlank()) return explicitId.trim();
        if (matchTitle == null || matchTitle.isBlank()) return null;
        String needle = matchTitle.trim().toLowerCase(java.util.Locale.ROOT);
        for (Map<String, Object> task : svc.listTasks(actor)) {
            String title = task.get("title") == null ? "" : String.valueOf(task.get("title")).toLowerCase(java.util.Locale.ROOT);
            if (title.contains(needle) || needle.contains(title)) {
                return task.get("taskId") == null ? null : String.valueOf(task.get("taskId"));
            }
        }
        return null;
    }

    private static Map<String, Object> genericMonthlyPlumGuidance(int month) {
        String stage;
        String summary;
        List<String> actions;
        switch (month) {
            case 1 -> {
                stage = "休眠期";
                summary = "冬季清园与整形修剪关键窗口，重点压低越冬病虫基数。";
                actions = List.of("完成冬季修剪、疏除病虫枝与枯死枝，剪口涂抹保护剂", "刮除树干老翘皮并清扫落叶僵果带出果园集中销毁", "树干涂白防冻防日灼，注意石硫合剂清园后与其他药剂间隔15-20天");
            }
            case 2 -> {
                stage = "休眠末期至萌动前";
                summary = "萌芽前彻底清园与春肥筹备，预防越冬红蜘蛛、介壳虫与流胶病。";
                actions = List.of("芽鳞松动露绿前喷施3-5波美度石硫合剂全园清园（严禁与酸性药剂或铜制剂混用）", "疏通果园排灌沟渠，检修滴灌管网", "对弱树酌情补施萌芽氮磷肥");
            }
            case 3 -> {
                stage = "萌动期至盛花期";
                summary = "保花防晚霜与花期授粉保护核心期，严禁花期使用伤蜂杀虫剂。";
                actions = List.of("初花至盛花期严禁喷施菊酯类、新烟碱类等对蜜蜂高毒的杀虫剂", "关注倒春寒预警，遇低温采用熏烟或喷施芸苔素/磷酸二氢钾防冻", "露白期可针对性预防花腐与细菌性穿孔病");
            }
            case 4 -> {
                stage = "谢花期至幼果期";
                summary = "谢花保果与第一次病虫害综合防控窗口（蚜虫、李实蜂、褐腐病、细菌性穿孔病）。";
                actions = List.of("谢花80%后及时防控蚜虫、李实蜂及细菌性穿孔病，严格核验药剂登记标签", "开展叶面补硼补钙，减少生理落果", "抹除背上旺长新梢，改善内膛通风透光");
            }
            case 5 -> {
                stage = "硬核期至果实膨大前期";
                summary = "疏果定果、水肥促膨与食心虫/褐腐病/穿孔病重点防控期，同时严控采前安全间隔期（PHI）。";
                actions = List.of("完成定果疏果，疏除畸形果、病虫果与过密果", "依据即将到来的采收窗口提前倒推安全间隔期（PHI），临近采收20天内严禁高残留化学喷药", "暴雨前后及时排水防积水裂果，悬挂食心虫性诱剂监测成虫高峰");
            }
            case 6 -> {
                stage = "果实膨大后期至成熟采收期";
                summary = "控水防裂、分批采收与采前安全间隔期红线严守期。";
                actions = List.of("临采收期严禁化学喷药，以物理诱捕、清理病落果和通风排湿为主", "雨季前深挖排水沟并保持土壤水分稳定，防突发暴雨裂果", "按果面转色度与固酸比分批采摘，采后及时田间预冷");
            }
            case 7 -> {
                stage = "中晚熟采收期至采后恢复期";
                summary = "完成采收预冷并迅速转入采后护叶恢复，防早期落叶。";
                actions = List.of("高海拔晚熟片区完成采收，采摘轻拿轻放防机械伤", "已采收地块及时叶面喷施磷酸二氢钾+中微肥恢复树势", "清理园内烂果与病枝，阻断褐腐病与炭疽病再侵染");
            }
            case 8 -> {
                stage = "采后恢复与花芽分化期";
                summary = "保叶促花芽分化，重点防控红蜘蛛、潜叶蛾与细菌性穿孔病。";
                actions = List.of("夏季轻剪疏除直立徒长枝，防止树冠郁闭", "监测叶片红蜘蛛与穿孔病斑，保护功能叶不早落", "遇持续高温干旱及时补水保叶");
            }
            case 9 -> {
                stage = "秋施基肥准备期";
                summary = "早秋施基肥黄金窗口启动，深翻改土壮树储能。";
                actions = List.of("开始采后深翻改土，结合施入腐熟有机肥与中微肥（按紫色土/黄泥土配方调整）", "继续保叶防病，促进花芽饱满分化", "检修果园道路与水肥设施");
            }
            case 10 -> {
                stage = "秋施基肥核心期";
                summary = "完成全年基肥施用（占全年肥量60%-70%），提升翌年坐果品质。";
                actions = List.of("放射沟或条沟施入有机无机复混肥与硅钙镁锌硼微肥，施后灌透定根水", "避免伤及骨干大根，促进秋根生长", "逐步控氮促枝条充实老熟");
            }
            case 11 -> {
                stage = "落叶期";
                summary = "自然落叶后清园准备与树干保护。";
                actions = List.of("集中清扫落叶、僵果与杂草，减少越冬虫卵与菌源", "检查树干流胶部位并做好刮治标记", "规划冬季整形修剪方案");
            }
            default -> {
                stage = "休眠期";
                summary = "深冬休眠管护、冬剪与清园防冻。";
                actions = List.of("推进冬季整形修剪与树干涂白防冻", "清除越冬僵果病枝，做好农资与有机肥储备", "复盘全年病虫害发生记录，制定来年综合防控历");
            }
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("month", month);
        entry.put("category", stage);
        entry.put("text", summary + " 重点措施：" + String.join("；", actions) + "。");
        entry.put("source", "巫山脆李品种级通用月度农事历（未绑定具体地块自动降级）");
        return data(
                "status", "READY",
                "scopeMode", "CROP_GENERIC",
                "crop", "巫山脆李",
                "month", month,
                "stage", stage,
                "notice", "当前会话未绑定具体农场或地块，已自动降级为巫山脆李通用月度农事指导。",
                "entries", List.of(entry)
        );
    }

    private static Map<String, Object> data(Object... entries) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < entries.length; i += 2) if (entries[i + 1] != null) result.put((String) entries[i], entries[i + 1]);
        return result;
    }

    private static double number(Object value) {
        if (value instanceof Number number) return number.doubleValue();
        if (value instanceof String text) {
            try { return Double.parseDouble(text.trim()); }
            catch (NumberFormatException ignored) { return 0; }
        }
        return 0;
    }
}
