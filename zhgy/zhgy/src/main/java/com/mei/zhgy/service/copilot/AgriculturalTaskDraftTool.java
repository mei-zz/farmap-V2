package com.mei.zhgy.service.copilot;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.mei.zhgy.service.agent.AgentContext;
import com.mei.zhgy.service.agent.AgentRuntime;
import com.mei.zhgy.service.agent.pi.PiAgentRuntime.ReadTool;
import com.mei.zhgy.service.agent.pi.PiAgentRuntime.ToolReply;
import com.mei.zhgy.service.operations.AgronomyDagGateService;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.mei.zhgy.service.copilot.CopilotToolArguments.*;

/** Validates an in-memory model proposal. Only the application can submit it for human approval. */
public final class AgriculturalTaskDraftTool {
    private static final Set<String> TYPES = Set.of("HARVEST", "INSPECTION", "IRRIGATION", "FERTILIZATION", "PRUNING", "SPRAY", "OTHER");
    private static final Set<String> FIELDS = Set.of(
            "fieldId", "title", "detail", "taskType", "scheduledFor", "precaution", "productId",
            "nodeKey", "dependsOn", "gates"
    );

    public record Batch(
            List<AgentRuntime.ScopedTaskDraft> tasks,
            @JsonInclude(JsonInclude.Include.NON_NULL) String planTitle,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> topoOrder,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Map<String, Object>> gateSummary
    ) {
        public Batch(List<AgentRuntime.ScopedTaskDraft> tasks) {
            this(tasks, null, List.of(), List.of());
        }

        public Batch {
            tasks = List.copyOf(tasks);
            topoOrder = topoOrder == null ? List.of() : List.copyOf(topoOrder);
            gateSummary = gateSummary == null ? List.of() : List.copyOf(gateSummary);
        }
    }

    public static ReadTool register(CopilotSecurityGuard guard, CopilotStableContext active, Long actor,
                                    AgriculturalEvidenceLedger ledger) {
        return tool("propose_task_draft", "验证一至八条待确认任务。每条任务都须关联已授权地块及本轮证据。此工具不会创建已执行的任务。",
                args -> propose(args, guard, active, actor, ledger),
                objects("tasks", "每项：fieldId、title、detail、taskType，可选 scheduledFor、precaution、nodeKey、dependsOn、gates。施药另须 productId 与本轮同地块同日核验。taskType 使用 HARVEST、INSPECTION、IRRIGATION、FERTILIZATION、PRUNING、SPRAY 或 OTHER", 8),
                strings("evidenceIds", "仅引用本轮实际取得的 [E#] 证据编号，不含括号", 16),
                text("planTitle", "可选的农事多步骤规划标题（当任务包含依赖边时填写）", 120));
    }

    private static ToolReply propose(CopilotToolArguments args, CopilotSecurityGuard guard, CopilotStableContext active,
                                     Long actor, AgriculturalEvidenceLedger ledger) {
        var ids = args.strings("evidenceIds");
        if (!ledger.supports(ids)) return invalid("evidenceIds", null, List.of(), "请先读取地块和已排任务，再填写本轮证据编号");
        String planTitle = args.text("planTitle");
        var tasks = new ArrayList<AgentRuntime.ScopedTaskDraft>();
        var dagNodes = new ArrayList<AgronomyDagGateService.DagNodeSpec>();
        var unique = new HashSet<List<String>>();
        boolean hasDagMetadata = planTitle != null && !planTitle.isBlank();

        int idx = 0;
        for (JsonNode item : args.get("tasks")) {
            idx++;
            var names = item.fieldNames();
            while (names.hasNext()) if (!FIELDS.contains(names.next())) return invalid("tasks", null, List.of(), "任务包含未声明字段");
            String title = textField(item, "title", 120);
            String detail = textField(item, "detail", 880);
            String type = textField(item, "taskType", 24);
            String field = textField(item, "fieldId", 128);
            String date = textField(item, "scheduledFor", 10);
            String precaution = textField(item, "precaution", 240);
            String nodeKey = textField(item, "nodeKey", 64);
            if (item.hasNonNull("fieldId") && field == null || item.hasNonNull("scheduledFor") && date == null
                    || item.hasNonNull("precaution") && precaution == null
                    || item.hasNonNull("nodeKey") && nodeKey == null) {
                return invalid("tasks", null, List.of(), "请检查可选的地块、日期、节点标识和注意事项字段");
            }
            String category = type == null ? "" : type.toUpperCase(Locale.ROOT);
            if (title == null || detail == null || !TYPES.contains(category)) {
                return invalid("tasks", null, TYPES.stream().sorted().toList(), "任务需要标题、详情和支持的任务类型");
            }
            var scope = guard.authorize(active, null, field, true, actor);
            if (scope.fieldId() == null) return invalid("tasks.fieldId", null, List.of(), "请指定任务对应的地块");
            if (date != null && !date.matches("\\d{4}-\\d{2}-\\d{2}")) return invalid("tasks.scheduledFor", item.get("scheduledFor"), List.of(), "请使用 YYYY-MM-DD");
            if (date != null) {
                try {
                    if (LocalDate.parse(date).isBefore(LocalDate.now(AgriculturalWeatherAdvisor.FARM_ZONE))) {
                        return ToolReply.error("DATE_IN_PAST");
                    }
                } catch (java.time.format.DateTimeParseException invalid) {
                    return invalid("tasks.scheduledFor", item.get("scheduledFor"), List.of(), "请输入有效的计划日期");
                }
            }
            var evidence = ledger.evidence(ids, scope.farmId(), scope.fieldId());
            if (evidence.isEmpty()) return ToolReply.error("EVIDENCE_SCOPE_UNAVAILABLE");
            boolean spray = "SPRAY".equals(category) || (title + detail + (precaution == null ? "" : precaution))
                    .matches("(?s).*(喷药|施用农药|喷施药剂|叶面施药|打药|石硫合剂|波尔多液|杀菌剂|杀虫剂).*");
            List<AgronomyDagGateService.DagDependencySpec> preDeps = parseDependsOn(item.get("dependsOn"));
            boolean isMultiStepOrGatedFuture = hasDagMetadata
                    || args.get("tasks").size() > 1
                    || (preDeps != null && !preDeps.isEmpty())
                    || (date != null && LocalDate.parse(date).isAfter(LocalDate.now(AgriculturalWeatherAdvisor.FARM_ZONE)));
            if (spray) {
                String productId = textField(item, "productId", 128);
                boolean verifiedSpray = "SPRAY".equals(category)
                        && productId != null
                        && ledger.supportsSpray(ids, scope.farmId(), scope.fieldId(), productId, date);
                if (verifiedSpray) {
                    title = "复核施药安排";
                    detail = "登记药剂编号：" + productId + "。按有效登记标签、认证条件、采收安全间隔及当天现场天气复核后处置。";
                    precaution = null;
                } else if (isMultiStepOrGatedFuture) {
                    category = "SPRAY";
                    if (!title.startsWith("【待门控复核】")) {
                        title = "【待门控复核】" + title;
                    }
                    detail = "【安全门控约束】本节点为分阶段规划中的待核验施药步骤，审批后自动挂载安全间隔期与气象窗口门控；实际执行前须核验登记标签、果园认证、采前安全间隔期及当日天气窗口，严禁未核验直接配药。原计划说明：" + detail;
                    precaution = "须满足前置安全间隔期、登记标签核验与适宜气象窗口后方可解锁执行";
                } else {
                    return ToolReply.error("SPRAY_LABEL_PHI_CERTIFICATION_REQUIRED");
                }
            }
            if (!unique.add(List.of(scope.fieldId(), title, date == null ? "" : date))) return ToolReply.error("DUPLICATE_DRAFT_TASK");
            var target = AgentContext.builder().farmId(scope.farmId().toString()).fieldId(scope.fieldId()).build();
            var draft = new AgentRuntime.TaskDraft(scope.fieldId(), title,
                    precaution == null ? detail : detail + "\n注意事项：" + precaution, date, evidence);
            tasks.add(new AgentRuntime.ScopedTaskDraft(target, draft, evidence));

            // Parse optional DAG metadata (nodeKey, dependsOn, gates)
            List<AgronomyDagGateService.DagDependencySpec> deps = parseDependsOn(item.get("dependsOn"));
            if (deps == null) {
                return invalid("tasks.dependsOn", item.get("dependsOn"), List.of(), "dependsOn 须为前置依赖数组，每项包含 from（以及可选 minDelayDays/maxDelayDays/conditionExpr）");
            }
            List<AgronomyDagGateService.DagGateSpec> gates = parseGates(item.get("gates"));
            if (gates == null) {
                return invalid("tasks.gates", item.get("gates"), List.of(), "gates 须为门控数组（字符串或含 gateType 的对象）");
            }
            if (nodeKey != null || !deps.isEmpty() || !gates.isEmpty()) {
                hasDagMetadata = true;
            }
            dagNodes.add(new AgronomyDagGateService.DagNodeSpec(
                    nodeKey != null ? nodeKey : "step-" + idx,
                    title,
                    detail,
                    category,
                    "HIGH",
                    date,
                    scope.fieldId(),
                    deps,
                    gates
            ));
        }

        if (!hasDagMetadata) {
            return ToolReply.result(new Batch(tasks));
        }

        try {
            var validated = AgronomyDagGateService.validateAndTopoSort(dagNodes);
            List<Map<String, Object>> gateSummary = new ArrayList<>();
            for (var vn : validated.nodes()) {
                var node = vn.node();
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("nodeKey", node.nodeKey());
                summary.put("title", node.title());
                summary.put("expectedStatus", vn.expectedStatus());
                summary.put("dependsOn", node.dependsOn().stream().map(AgronomyDagGateService.DagDependencySpec::from).toList());
                summary.put("gates", node.gates().stream().map(AgronomyDagGateService.DagGateSpec::gateType).toList());
                gateSummary.add(summary);
            }
            return ToolReply.result(new Batch(tasks, planTitle, validated.topoOrder(), gateSummary));
        } catch (AgronomyDagGateService.DagException ex) {
            if ("DAG_CYCLE_DETECTED".equals(ex.getCode())) {
                return ToolReply.error("DAG_CYCLE_DETECTED");
            }
            return invalid("tasks", null, List.of(), ex.getMessage());
        }
    }

    private static List<AgronomyDagGateService.DagDependencySpec> parseDependsOn(JsonNode node) {
        if (node == null || node.isNull()) return List.of();
        if (!node.isArray()) return null;
        List<AgronomyDagGateService.DagDependencySpec> result = new ArrayList<>();
        for (JsonNode entry : node) {
            if (entry.isTextual()) {
                String from = entry.asText().trim();
                if (from.isEmpty()) return null;
                result.add(new AgronomyDagGateService.DagDependencySpec(from, "FINISH_TO_START", 0, null, null));
            } else if (entry.isObject()) {
                String from = textField(entry, "from", 64);
                if (from == null) return null;
                String edgeType = textField(entry, "edgeType", 32);
                Integer minDelay = entry.hasNonNull("minDelayDays") && entry.get("minDelayDays").canConvertToInt()
                        ? entry.get("minDelayDays").intValue() : 0;
                Integer maxDelay = entry.hasNonNull("maxDelayDays") && entry.get("maxDelayDays").canConvertToInt()
                        ? entry.get("maxDelayDays").intValue() : null;
                String cond = textField(entry, "conditionExpr", 512);
                result.add(new AgronomyDagGateService.DagDependencySpec(from, edgeType, minDelay, maxDelay, cond));
            } else {
                return null;
            }
        }
        return result;
    }

    private static List<AgronomyDagGateService.DagGateSpec> parseGates(JsonNode node) {
        if (node == null || node.isNull()) return List.of();
        if (!node.isArray()) return null;
        List<AgronomyDagGateService.DagGateSpec> result = new ArrayList<>();
        for (JsonNode entry : node) {
            if (entry.isTextual()) {
                String gateType = entry.asText().trim();
                if (!gateType.isEmpty()) {
                    result.add(new AgronomyDagGateService.DagGateSpec(gateType, Map.of()));
                }
            } else if (entry.isObject()) {
                String gateType = textField(entry, "gateType", 48);
                if (gateType == null) gateType = textField(entry, "type", 48);
                if (gateType == null) return null;
                result.add(new AgronomyDagGateService.DagGateSpec(gateType, Map.of()));
            } else {
                return null;
            }
        }
        return result;
    }

    private static String textField(JsonNode value, String key, int max) {
        JsonNode node = value.path(key);
        if (!node.isTextual()) return null;
        String text = node.textValue().trim();
        return text.isEmpty() || text.length() > max ? null : text;
    }
}
