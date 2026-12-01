package com.mei.zhgy.service.operations;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mei.zhgy.service.agent.AgronomyPolicyEngineService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Lightweight agronomy DAG planner and gate engine.
 * <p>
 * Supports static Kahn topological sort with cycle detection (up to 8 nodes),
 * automatic WEATHER_WINDOW and SPRAY_CLEARANCE gate injection for SPRAY tasks,
 * atomic plan approval into {@code agent_operations_tasks}, post-completion
 * downstream unlock evaluation, and daily 06:30 scheduled gate sweeps.
 */
@Service
public class AgronomyDagGateService {
    private static final Logger log = LoggerFactory.getLogger(AgronomyDagGateService.class);
    public static final int MAX_DAG_NODES = 8;
    private static final ZoneId AGRONOMY_ZONE = ZoneId.of("Asia/Shanghai");

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;
    private AgronomyPolicyEngineService policyEngineService;
    private volatile boolean schemaChecked;

    @Autowired
    public AgronomyDagGateService(@Autowired(required = false) DataSource dataSource,
                                  ObjectMapper objectMapper,
                                  @Autowired(required = false) AgronomyPolicyEngineService policyEngineService) {
        this.dataSource = dataSource;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        this.policyEngineService = policyEngineService;
    }

    public AgronomyDagGateService(DataSource dataSource, ObjectMapper objectMapper) {
        this(dataSource, objectMapper, null);
    }

    public void setPolicyEngineService(AgronomyPolicyEngineService policyEngineService) {
        this.policyEngineService = policyEngineService;
    }

    // ==================== Static DAG Validation & Kahn Topo Sort ====================

    /**
     * Validates a DAG specification (1..8 nodes, unique keys, valid edge targets, no cycles)
     * using Kahn's topological sort, auto-enriches SPRAY nodes with WEATHER_WINDOW and
     * SPRAY_CLEARANCE gates, and computes expected initial task status (READY vs BLOCKED).
     */
    public static DagValidationResult validateAndTopoSort(List<DagNodeSpec> rawNodes) {
        if (rawNodes == null || rawNodes.isEmpty()) {
            throw new DagException(400, "DAG_VALIDATION_FAILED", "农事规划至少需要包含 1 个节点");
        }
        if (rawNodes.size() > MAX_DAG_NODES) {
            throw new DagException(400, "DAG_NODE_LIMIT_EXCEEDED",
                    "单个农事 DAG 规划最多允许 " + MAX_DAG_NODES + " 个节点，当前提交了 " + rawNodes.size() + " 个");
        }

        Map<String, DagNodeSpec> byKey = new LinkedHashMap<>();
        for (int i = 0; i < rawNodes.size(); i++) {
            DagNodeSpec raw = rawNodes.get(i);
            if (raw == null) {
                throw new DagException(400, "DAG_VALIDATION_FAILED", "节点列表包含空项");
            }
            String key = trimToNull(raw.nodeKey());
            if (key == null) {
                key = "step-" + (i + 1);
            }
            if (key.length() > 64) {
                throw new DagException(400, "DAG_VALIDATION_FAILED", "节点 nodeKey 长度不能超过 64 个字符: " + key);
            }
            if (byKey.containsKey(key)) {
                throw new DagException(400, "DAG_VALIDATION_FAILED", "节点 nodeKey 重复: " + key);
            }
            String title = trimToNull(raw.title());
            if (title == null) {
                throw new DagException(400, "DAG_VALIDATION_FAILED", "节点 " + key + " 缺少 title");
            }
            String taskType = normalizeTaskType(raw.taskType());
            String priority = normalizePriority(raw.priority());
            List<DagDependencySpec> deps = sanitizeDependencies(raw.dependsOn());
            List<DagGateSpec> gates = enrichGates(taskType, title, raw.detail(), raw.gates());

            byKey.put(key, new DagNodeSpec(
                    key, title, trimToNull(raw.detail()), taskType, priority,
                    trimToNull(raw.scheduledFor()), trimToNull(raw.fieldId()), deps, gates
            ));
        }

        Map<String, Integer> inDegree = new LinkedHashMap<>();
        Map<String, List<String>> adjacency = new LinkedHashMap<>();
        for (String key : byKey.keySet()) {
            inDegree.put(key, 0);
            adjacency.put(key, new ArrayList<>());
        }

        for (DagNodeSpec node : byKey.values()) {
            Set<String> seenFrom = new HashSet<>();
            for (DagDependencySpec dep : node.dependsOn()) {
                String from = dep.from();
                if (from.equals(node.nodeKey())) {
                    throw new DagException(400, "DAG_CYCLE_DETECTED",
                            "检测到自环依赖: 节点 " + node.nodeKey() + " 不能依赖自身");
                }
                if (!byKey.containsKey(from)) {
                    throw new DagException(400, "DAG_VALIDATION_FAILED",
                            "节点 " + node.nodeKey() + " 引用了不存在的前置节点: " + from);
                }
                if (!seenFrom.add(from)) {
                    continue;
                }
                adjacency.get(from).add(node.nodeKey());
                inDegree.put(node.nodeKey(), inDegree.get(node.nodeKey()) + 1);
            }
        }

        // Kahn's topological sort
        Deque<String> queue = new ArrayDeque<>();
        for (Map.Entry<String, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                queue.addLast(entry.getKey());
            }
        }

        List<String> topoOrder = new ArrayList<>();
        while (!queue.isEmpty()) {
            String current = queue.removeFirst();
            topoOrder.add(current);
            for (String next : adjacency.get(current)) {
                int updated = inDegree.get(next) - 1;
                inDegree.put(next, updated);
                if (updated == 0) {
                    queue.addLast(next);
                }
            }
        }

        if (topoOrder.size() < byKey.size()) {
            List<String> cycleNodes = inDegree.entrySet().stream()
                    .filter(e -> e.getValue() > 0)
                    .map(Map.Entry::getKey)
                    .toList();
            throw new DagException(400, "DAG_CYCLE_DETECTED",
                    "农事 DAG 存在循环依赖，涉及节点: " + String.join(", ", cycleNodes));
        }

        List<ValidatedNode> orderedNodes = new ArrayList<>();
        for (String key : topoOrder) {
            DagNodeSpec node = byKey.get(key);
            String expectedStatus = node.dependsOn().isEmpty() ? "READY" : "BLOCKED";
            orderedNodes.add(new ValidatedNode(node, expectedStatus));
        }

        return new DagValidationResult(topoOrder, orderedNodes);
    }

    private static List<DagDependencySpec> sanitizeDependencies(List<DagDependencySpec> rawDeps) {
        if (rawDeps == null || rawDeps.isEmpty()) {
            return List.of();
        }
        List<DagDependencySpec> result = new ArrayList<>();
        for (DagDependencySpec dep : rawDeps) {
            if (dep == null) continue;
            String from = trimToNull(dep.from());
            if (from == null) {
                throw new DagException(400, "DAG_VALIDATION_FAILED", "依赖边缺少前置节点 from");
            }
            int minDelay = dep.minDelayDays() == null ? 0 : dep.minDelayDays();
            if (minDelay < 0) {
                throw new DagException(400, "DAG_VALIDATION_FAILED", "minDelayDays 不能为负数");
            }
            Integer maxDelay = dep.maxDelayDays();
            if (maxDelay != null && maxDelay < minDelay) {
                throw new DagException(400, "DAG_VALIDATION_FAILED", "maxDelayDays 不能小于 minDelayDays");
            }
            String edgeType = trimToNull(dep.edgeType());
            result.add(new DagDependencySpec(
                    from,
                    edgeType == null ? "FINISH_TO_START" : edgeType.toUpperCase(Locale.ROOT),
                    minDelay,
                    maxDelay,
                    trimToNull(dep.conditionExpr())
            ));
        }
        return result;
    }

    private static List<DagGateSpec> enrichGates(String taskType, String title, String detail, List<DagGateSpec> rawGates) {
        Map<String, DagGateSpec> gatesByType = new LinkedHashMap<>();
        if (rawGates != null) {
            for (DagGateSpec gate : rawGates) {
                if (gate == null || trimToNull(gate.gateType()) == null) continue;
                String normalizedType = gate.gateType().trim().toUpperCase(Locale.ROOT);
                gatesByType.put(normalizedType, new DagGateSpec(normalizedType, gate.config() == null ? Map.of() : gate.config()));
            }
        }
        boolean isSpray = "SPRAY".equals(taskType) || looksLikeSpray(title, detail);
        if (isSpray) {
            gatesByType.putIfAbsent("WEATHER_WINDOW", new DagGateSpec("WEATHER_WINDOW",
                    Map.of("autoAdded", true, "rule", "todaySprayWindow != AVOID")));
            gatesByType.putIfAbsent("SPRAY_CLEARANCE", new DagGateSpec("SPRAY_CLEARANCE",
                    Map.of("autoAdded", true, "rule", "no PHI or lime-sulfur compatibility redline")));
        }
        return new ArrayList<>(gatesByType.values());
    }

    private static boolean looksLikeSpray(String title, String detail) {
        String text = ((title == null ? "" : title) + " " + (detail == null ? "" : detail));
        return text.matches("(?s).*(喷药|施药|施用农药|喷施药剂|叶面施药|打药).*");
    }

    // ==================== Core Service APIs ====================

    /**
     * POST /api/copilot/plan-drafts
     * Validates DAG topology and persists a DRAFT plan in {@code agent_operation_plans}.
     */
    public Map<String, Object> createPlanDraft(PlanDraftCommand command, Long actorId) {
        requireDataSource();
        if (command == null) {
            throw new DagException(400, "DAG_VALIDATION_FAILED", "请求体不能为空");
        }
        String title = trimToNull(command.title());
        if (title == null) {
            throw new DagException(400, "DAG_VALIDATION_FAILED", "规划标题 title 不能为空");
        }
        DagValidationResult validation = validateAndTopoSort(command.nodes());

        String planId = "plan-" + UUID.randomUUID();
        Instant now = Instant.now();
        String dslJson = serializeDsl(validation.nodes());

        try (Connection conn = dataSource.getConnection()) {
            ensureSchema(conn);
            String sql = "INSERT INTO agent_operation_plans "
                    + "(plan_id, farm_id, field_id, crop_code, title, scenario_code, status, agent_run_id, dag_dsl_json, owner_user_id, created_at, updated_at) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, planId);
                setNullableInt(ps, 2, command.farmId());
                ps.setString(3, trimToNull(command.fieldId()));
                ps.setString(4, trimToNull(command.cropCode()));
                ps.setString(5, title);
                ps.setString(6, trimToNull(command.scenarioCode()));
                ps.setString(7, "DRAFT");
                ps.setString(8, trimToNull(command.agentRunId()));
                ps.setString(9, dslJson);
                setNullableLong(ps, 10, actorId);
                ps.setTimestamp(11, Timestamp.from(now));
                ps.setTimestamp(12, Timestamp.from(now));
                ps.executeUpdate();
            }
        } catch (DagException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DagException(503, "OPERATIONS_PERSISTENCE_UNAVAILABLE", "保存农事 DAG 规划草稿失败: " + ex.getMessage());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("planId", planId);
        result.put("farmId", command.farmId());
        result.put("fieldId", trimToNull(command.fieldId()));
        result.put("cropCode", trimToNull(command.cropCode()));
        result.put("title", title);
        result.put("scenarioCode", trimToNull(command.scenarioCode()));
        result.put("status", "DRAFT");
        result.put("topoOrder", validation.topoOrder());
        result.put("nodes", validation.nodes().stream().map(this::validatedNodeToMap).toList());
        result.put("createdAt", now.toString());
        return result;
    }

    /**
     * POST /api/operations/plans/{planId}/approve
     * Atomically approves a DRAFT plan: creates OPEN tasks for root nodes, BLOCKED tasks
     * for dependent nodes, writes edges and gate checks, and transitions the plan to ACTIVE.
     */
    public Map<String, Object> approvePlan(String planId, List<NodeOverride> overrides, Long actorId) {
        requireDataSource();
        if (trimToNull(planId) == null) {
            throw new DagException(400, "DAG_VALIDATION_FAILED", "planId 不能为空");
        }

        Map<String, NodeOverride> overrideMap = new HashMap<>();
        if (overrides != null) {
            for (NodeOverride ov : overrides) {
                if (ov != null && trimToNull(ov.nodeKey()) != null) {
                    overrideMap.put(ov.nodeKey().trim(), ov);
                }
            }
        }

        try (Connection conn = dataSource.getConnection()) {
            ensureSchema(conn);
            conn.setAutoCommit(false);
            try {
                PlanRow plan = findPlan(conn, planId, true);
                if (plan == null) {
                    throw new DagException(404, "PLAN_NOT_FOUND", "农事规划不存在: " + planId);
                }
                authorizePlan(plan, actorId);
                if (!"DRAFT".equalsIgnoreCase(plan.status())) {
                    throw new DagException(409, "PLAN_ALREADY_PROCESSED",
                            "规划当前状态为 " + plan.status() + "，仅 DRAFT 状态允许审批");
                }

                List<DagNodeSpec> dslNodes = parseDslNodes(plan.dagDslJson());
                List<DagNodeSpec> mergedNodes = new ArrayList<>();
                for (DagNodeSpec node : dslNodes) {
                    NodeOverride ov = overrideMap.get(node.nodeKey());
                    if (ov == null) {
                        mergedNodes.add(node);
                    } else {
                        String newTitle = trimToNull(ov.title()) != null ? ov.title().trim() : node.title();
                        String newDetail = trimToNull(ov.detail()) != null ? ov.detail().trim() : node.detail();
                        String newPriority = trimToNull(ov.priority()) != null ? normalizePriority(ov.priority()) : node.priority();
                        String newScheduledFor = trimToNull(ov.scheduledFor()) != null ? ov.scheduledFor().trim() : node.scheduledFor();
                        mergedNodes.add(new DagNodeSpec(
                                node.nodeKey(), newTitle, newDetail, node.taskType(), newPriority,
                                newScheduledFor, node.fieldId(), node.dependsOn(), node.gates()
                        ));
                    }
                }

                DagValidationResult validation = validateAndTopoSort(mergedNodes);
                Instant now = Instant.now();
                String actorStr = actorId == null ? "FarMap Agent" : String.valueOf(actorId);

                Map<String, String> nodeKeyToTaskId = new LinkedHashMap<>();
                List<Map<String, Object>> createdTasks = new ArrayList<>();
                List<Map<String, Object>> createdEdges = new ArrayList<>();
                List<Map<String, Object>> createdGates = new ArrayList<>();

                // 1. Insert tasks in topological order
                for (ValidatedNode vn : validation.nodes()) {
                    DagNodeSpec node = vn.node();
                    String taskId = "task-" + UUID.randomUUID();
                    String actionId = "plan:" + planId + ":" + node.nodeKey();
                    boolean isRoot = node.dependsOn().isEmpty();
                    String taskStatus = isRoot ? "OPEN" : "BLOCKED";
                    String gateStatus = isRoot ? "READY" : "BLOCKED";
                    String fieldId = node.fieldId() != null ? node.fieldId() : plan.fieldId();

                    nodeKeyToTaskId.put(node.nodeKey(), taskId);

                    insertPlanTask(conn, taskId, actionId, node.title(), fieldId, plan.agentRunId(),
                            taskStatus, node.priority(), actorStr, now, actorId,
                            node.detail(), node.scheduledFor(), planId, node.nodeKey(), gateStatus);

                    insertTaskEvent(conn, taskId, "TASK_CREATED", null, taskStatus, actorStr,
                            isRoot ? "DAG 根节点审批生效" : "DAG 下游节点审批落库（等待前置与门控）",
                            json(Map.of("planId", planId, "nodeKey", node.nodeKey(), "taskType", node.taskType())),
                            now);

                    Map<String, Object> taskMap = new LinkedHashMap<>();
                    taskMap.put("taskId", taskId);
                    taskMap.put("planId", planId);
                    taskMap.put("planNodeKey", node.nodeKey());
                    taskMap.put("title", node.title());
                    taskMap.put("detail", node.detail());
                    taskMap.put("taskType", node.taskType());
                    taskMap.put("fieldId", fieldId);
                    taskMap.put("status", taskStatus);
                    taskMap.put("gateStatus", gateStatus);
                    taskMap.put("priority", node.priority());
                    taskMap.put("scheduledFor", node.scheduledFor());
                    taskMap.put("unlockEarliestAt", null);
                    createdTasks.add(taskMap);
                }

                // 2. Insert dependency edges
                for (ValidatedNode vn : validation.nodes()) {
                    DagNodeSpec node = vn.node();
                    String toTaskId = nodeKeyToTaskId.get(node.nodeKey());
                    for (DagDependencySpec dep : node.dependsOn()) {
                        String fromTaskId = nodeKeyToTaskId.get(dep.from());
                        String edgeId = "edge-" + UUID.randomUUID();
                        insertEdge(conn, edgeId, planId, fromTaskId, toTaskId,
                                dep.edgeType(), dep.minDelayDays(), dep.maxDelayDays(), dep.conditionExpr(), now);

                        Map<String, Object> edgeMap = new LinkedHashMap<>();
                        edgeMap.put("edgeId", edgeId);
                        edgeMap.put("planId", planId);
                        edgeMap.put("fromNodeKey", dep.from());
                        edgeMap.put("toNodeKey", node.nodeKey());
                        edgeMap.put("fromTaskId", fromTaskId);
                        edgeMap.put("toTaskId", toTaskId);
                        edgeMap.put("edgeType", dep.edgeType());
                        edgeMap.put("minDelayDays", dep.minDelayDays());
                        edgeMap.put("maxDelayDays", dep.maxDelayDays());
                        edgeMap.put("conditionExpr", dep.conditionExpr());
                        createdEdges.add(edgeMap);
                    }
                }

                // 3. Insert gate checks
                for (ValidatedNode vn : validation.nodes()) {
                    DagNodeSpec node = vn.node();
                    String taskId = nodeKeyToTaskId.get(node.nodeKey());
                    boolean isRoot = node.dependsOn().isEmpty();
                    for (DagGateSpec gate : node.gates()) {
                        String gateId = "gate-" + UUID.randomUUID();
                        String initialGateStatus = isRoot ? "PASSED" : "PENDING";
                        String initialReason = isRoot ? "根节点已随审批放行" : "等待前置任务完成及门控校验";
                        insertGateCheck(conn, gateId, taskId, gate.gateType(), json(gate.config()),
                                initialGateStatus, initialReason, isRoot ? now : null);

                        Map<String, Object> gateMap = new LinkedHashMap<>();
                        gateMap.put("gateId", gateId);
                        gateMap.put("taskId", taskId);
                        gateMap.put("nodeKey", node.nodeKey());
                        gateMap.put("gateType", gate.gateType());
                        gateMap.put("gateConfig", gate.config());
                        gateMap.put("gateStatus", initialGateStatus);
                        gateMap.put("lastReason", initialReason);
                        gateMap.put("checkedAt", isRoot ? now.toString() : null);
                        createdGates.add(gateMap);
                    }
                }

                // 4. Update plan to ACTIVE with updated DSL
                String updatedDslJson = serializeDsl(validation.nodes());
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE agent_operation_plans SET status='ACTIVE', dag_dsl_json=?, updated_at=? WHERE plan_id=?")) {
                    ps.setString(1, updatedDslJson);
                    ps.setTimestamp(2, Timestamp.from(now));
                    ps.setString(3, planId);
                    ps.executeUpdate();
                }

                conn.commit();

                Map<String, Object> response = new LinkedHashMap<>();
                response.put("planId", planId);
                response.put("farmId", plan.farmId());
                response.put("fieldId", plan.fieldId());
                response.put("cropCode", plan.cropCode());
                response.put("title", plan.title());
                response.put("scenarioCode", plan.scenarioCode());
                response.put("status", "ACTIVE");
                response.put("topoOrder", validation.topoOrder());
                response.put("tasks", createdTasks);
                response.put("edges", createdEdges);
                response.put("gates", createdGates);
                response.put("approvedAt", now.toString());
                return response;
            } catch (Exception ex) {
                rollback(conn);
                if (ex instanceof DagException de) throw de;
                throw new DagException(503, "OPERATIONS_PERSISTENCE_UNAVAILABLE", "审批农事规划事务失败: " + ex.getMessage());
            } finally {
                resetAutoCommit(conn);
            }
        } catch (DagException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DagException(503, "OPERATIONS_PERSISTENCE_UNAVAILABLE", "审批农事规划失败: " + ex.getMessage());
        }
    }

    /**
     * GET /api/operations/plans
     * Lists all DAG plans owned by the current user, hydrated with tasks, edges, and gates.
     */
    public List<Map<String, Object>> listPlans(Long actorId) {
        requireDataSource();
        List<Map<String, Object>> result = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            ensureSchema(conn);
            List<PlanRow> plans = new ArrayList<>();
            String sql = actorId == null
                    ? "SELECT plan_id,farm_id,field_id,crop_code,title,scenario_code,status,agent_run_id,dag_dsl_json,owner_user_id,created_at,updated_at FROM agent_operation_plans ORDER BY created_at DESC LIMIT 100"
                    : "SELECT plan_id,farm_id,field_id,crop_code,title,scenario_code,status,agent_run_id,dag_dsl_json,owner_user_id,created_at,updated_at FROM agent_operation_plans WHERE owner_user_id=? ORDER BY created_at DESC LIMIT 100";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                if (actorId != null) ps.setLong(1, actorId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        plans.add(readPlanRow(rs));
                    }
                }
            }
            for (PlanRow plan : plans) {
                result.add(hydratePlan(conn, plan));
            }
            return result;
        } catch (DagException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DagException(503, "OPERATIONS_PERSISTENCE_UNAVAILABLE", "查询农事规划列表失败: " + ex.getMessage());
        }
    }

    /**
     * POST /api/operations/plans/{planId}/reevaluate-gates
     * Re-evaluates all BLOCKED tasks in the plan against upstream completion, delay windows,
     * and live weather/spray policy gates via {@link AgronomyPolicyEngineService}.
     */
    public Map<String, Object> reevaluatePlanGates(String planId, Long actorId) {
        requireDataSource();
        if (trimToNull(planId) == null) {
            throw new DagException(400, "DAG_VALIDATION_FAILED", "planId 不能为空");
        }
        return reevaluatePlanGatesInternal(planId, actorId, false);
    }

    // ==================== C3 Weather Reschedule Suggestion & Atomic Apply ====================

    /**
     * POST /api/operations/plans/{planId}/suggest-weather-reschedule
     * Scans all unfinished nodes (OPEN / BLOCKED) in topological order against live
     * {@link AgronomyPolicyEngineService} weather alerts (or optional simulated {@code forceRainDate})
     * and computes cascaded reschedule dates respecting {@code minDelayDays}.
     */
    public Map<String, Object> suggestWeatherReschedule(String planId,
                                                        WeatherRescheduleSuggestCommand command,
                                                        Long actorId) {
        requireDataSource();
        if (trimToNull(planId) == null) {
            throw new DagException(400, "DAG_VALIDATION_FAILED", "planId 不能为空");
        }
        LocalDate forcedRainDate = null;
        if (command != null && trimToNull(command.forceRainDate()) != null) {
            forcedRainDate = parseIsoDateStrict(command.forceRainDate().trim(), "forceRainDate");
        }
        Integer requestedShiftDays = command == null ? null : command.shiftDays();
        if (requestedShiftDays != null && (requestedShiftDays < 1 || requestedShiftDays > 30)) {
            throw new DagException(400, "DAG_VALIDATION_FAILED", "shiftDays 必须在 1 到 30 之间");
        }

        try (Connection conn = dataSource.getConnection()) {
            ensureSchema(conn);
            PlanRow plan = findPlan(conn, planId, false);
            if (plan == null) {
                throw new DagException(404, "PLAN_NOT_FOUND", "农事规划不存在: " + planId);
            }
            authorizePlan(plan, actorId);

            Map<String, Object> policyResult = evaluatePolicySafely(plan);
            String sprayWindow = policyResult == null ? "OPTIMAL"
                    : String.valueOf(policyResult.getOrDefault("todaySprayWindow", "OPTIMAL"));
            String sprayWindowReason = policyResult == null ? "未检测到实时气象阻断"
                    : String.valueOf(policyResult.getOrDefault("sprayWindowReason", "气象条件允许"));

            LocalDate today = LocalDate.now(AGRONOMY_ZONE);
            boolean rainAffected = false;
            String triggerSource = "NONE";
            LocalDate rainStart = null;
            LocalDate rainEnd = null;
            int effectiveShiftDays = requestedShiftDays != null ? requestedShiftDays : 2;
            String rainReason;

            if (forcedRainDate != null) {
                rainAffected = true;
                triggerSource = "SIMULATED_RAIN";
                rainStart = forcedRainDate;
                rainEnd = forcedRainDate.plusDays(effectiveShiftDays - 1L);
                rainReason = "模拟降雨预警（" + rainStart + (effectiveShiftDays > 1 ? " 至 " + rainEnd : "")
                        + "），建议顺延 " + effectiveShiftDays + " 天";
            } else {
                int consecutiveRainDays = extractConsecutiveRainDays(policyResult);
                boolean liveRainOrAvoid = "AVOID".equalsIgnoreCase(sprayWindow)
                        || consecutiveRainDays >= 1
                        || isPolicyRainy(policyResult);
                if (liveRainOrAvoid) {
                    rainAffected = true;
                    triggerSource = "LIVE_POLICY_ENGINE";
                    if (requestedShiftDays == null) {
                        effectiveShiftDays = Math.max(1, consecutiveRainDays > 0 ? consecutiveRainDays : 2);
                    }
                    rainStart = today;
                    rainEnd = today.plusDays(effectiveShiftDays - 1L);
                    rainReason = "实时气象预警（" + sprayWindow + "）：" + sprayWindowReason;
                } else {
                    rainReason = "当前气象窗口平稳（" + sprayWindow + "），暂无降雨顺延风险";
                }
            }

            List<TaskRow> planTasks = loadPlanTasks(conn, planId);
            List<EdgeRow> planEdges = loadPlanEdges(conn, planId);

            Map<String, TaskRow> taskById = new LinkedHashMap<>();
            for (TaskRow t : planTasks) {
                taskById.put(t.taskId(), t);
            }
            Map<String, List<EdgeRow>> incomingByTask = new HashMap<>();
            Map<String, List<EdgeRow>> outgoingByTask = new HashMap<>();
            for (EdgeRow e : planEdges) {
                incomingByTask.computeIfAbsent(e.toTaskId(), k -> new ArrayList<>()).add(e);
                outgoingByTask.computeIfAbsent(e.fromTaskId(), k -> new ArrayList<>()).add(e);
            }

            List<TaskRow> topoTasks = sortTasksTopologically(planTasks, planEdges);
            Map<String, LocalDate> effectiveDateByTask = new HashMap<>();
            Map<String, String> shiftedNodeReason = new HashMap<>();
            List<Map<String, Object>> suggestions = new ArrayList<>();

            for (TaskRow task : topoTasks) {
                String status = task.status() == null ? "" : task.status().toUpperCase(Locale.ROOT);
                if ("COMPLETED".equals(status)) {
                    LocalDate doneDate = task.completedAt() != null
                            ? task.completedAt().atZone(AGRONOMY_ZONE).toLocalDate()
                            : parseIsoDateLenient(task.scheduledFor());
                    if (doneDate != null) {
                        effectiveDateByTask.put(task.taskId(), doneDate);
                    }
                    continue;
                }
                if ("CANCELLED".equals(status)) {
                    continue;
                }

                // Target unfinished nodes: OPEN / BLOCKED (also tolerate ASSIGNED / IN_PROGRESS safely)
                boolean isCandidateStatus = "OPEN".equals(status) || "BLOCKED".equals(status);
                LocalDate currentDate = parseIsoDateLenient(task.scheduledFor());
                LocalDate baselineDate = currentDate != null ? currentDate : today;
                LocalDate proposedDate = baselineDate;

                boolean directRainHit = false;
                boolean cascadeHit = false;
                List<String> reasons = new ArrayList<>();

                // 1. Direct rain check
                if (rainAffected && isCandidateStatus && rainStart != null && rainEnd != null
                        && !baselineDate.isBefore(rainStart) && !baselineDate.isAfter(rainEnd)) {
                    LocalDate afterRain = rainEnd.plusDays(1L);
                    if (afterRain.isAfter(proposedDate)) {
                        proposedDate = afterRain;
                    }
                    directRainHit = true;
                    reasons.add(rainReason);
                }

                // 2. Cascade minDelayDays from upstream nodes
                List<EdgeRow> incoming = incomingByTask.getOrDefault(task.taskId(), List.of());
                for (EdgeRow edge : incoming) {
                    LocalDate upstreamDate = effectiveDateByTask.get(edge.fromTaskId());
                    if (upstreamDate == null) continue;
                    LocalDate minAllowed = upstreamDate.plusDays(edge.minDelayDays());
                    if (minAllowed.isAfter(proposedDate)) {
                        proposedDate = minAllowed;
                        cascadeHit = true;
                        TaskRow upstream = taskById.get(edge.fromTaskId());
                        String upLabel = upstream != null && upstream.planNodeKey() != null
                                ? upstream.planNodeKey() : edge.fromTaskId();
                        reasons.add("前置节点 " + upLabel + " 顺延至 " + upstreamDate
                                + "，按最小安全间隔 " + edge.minDelayDays() + " 天级联顺延");
                    } else if (shiftedNodeReason.containsKey(edge.fromTaskId()) && !cascadeHit && !directRainHit) {
                        // Upstream shifted, check if existing date still respects minDelayDays
                        if (baselineDate.isBefore(minAllowed)) {
                            proposedDate = minAllowed;
                            cascadeHit = true;
                            TaskRow upstream = taskById.get(edge.fromTaskId());
                            String upLabel = upstream != null && upstream.planNodeKey() != null
                                    ? upstream.planNodeKey() : edge.fromTaskId();
                            reasons.add("前置节点 " + upLabel + " 顺延至 " + upstreamDate
                                    + "，按最小安全间隔 " + edge.minDelayDays() + " 天级联顺延");
                        }
                    }
                }

                // 3. Re-check if cascaded date lands inside the rain window
                if (rainAffected && isCandidateStatus && rainStart != null && rainEnd != null
                        && !proposedDate.isBefore(rainStart) && !proposedDate.isAfter(rainEnd)) {
                    proposedDate = rainEnd.plusDays(1L);
                    directRainHit = true;
                    if (!reasons.contains(rainReason)) {
                        reasons.add(rainReason);
                    }
                }

                effectiveDateByTask.put(task.taskId(), proposedDate);

                if (isCandidateStatus && (directRainHit || cascadeHit) && proposedDate.isAfter(baselineDate)) {
                    long deltaDays = ChronoUnit.DAYS.between(baselineDate, proposedDate);
                    String combinedReason = String.join("；", reasons);
                    shiftedNodeReason.put(task.taskId(), combinedReason);

                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("taskId", task.taskId());
                    item.put("planNodeKey", task.planNodeKey());
                    item.put("title", task.title());
                    item.put("status", task.status());
                    item.put("currentScheduledFor", task.scheduledFor() != null ? task.scheduledFor() : baselineDate.toString());
                    item.put("suggestedScheduledFor", proposedDate.toString());
                    item.put("deltaDays", deltaDays);
                    item.put("impactType", directRainHit ? "DIRECT_RAIN" : "CASCADE_DELAY");
                    item.put("reason", combinedReason);
                    suggestions.add(item);
                }
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("planId", planId);
            result.put("planTitle", plan.title());
            result.put("rainAffected", rainAffected);
            result.put("triggerSource", triggerSource);
            result.put("rainDate", rainStart == null ? null : rainStart.toString());
            result.put("rainWindowEnd", rainEnd == null ? null : rainEnd.toString());
            result.put("shiftDays", effectiveShiftDays);
            result.put("todaySprayWindow", sprayWindow);
            result.put("sprayWindowReason", sprayWindowReason);
            result.put("affectedCount", suggestions.size());
            result.put("suggestions", suggestions);
            result.put("checkedAt", Instant.now().toString());
            return result;
        } catch (DagException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DagException(503, "OPERATIONS_PERSISTENCE_UNAVAILABLE", "生成气象顺延重排建议失败: " + ex.getMessage());
        }
    }

    /**
     * POST /api/operations/plans/{planId}/apply-reschedule
     * Atomically updates {@code scheduled_for}, synchronizes {@code unlock_earliest_at},
     * and appends {@code WEATHER_RESCHEDULED} audit events to {@code operations_task_events}
     * within a single database transaction.
     */
    public Map<String, Object> applyWeatherReschedule(String planId,
                                                      List<RescheduleUpdateItem> updates,
                                                      Long actorId) {
        requireDataSource();
        if (trimToNull(planId) == null) {
            throw new DagException(400, "DAG_VALIDATION_FAILED", "planId 不能为空");
        }
        if (updates == null || updates.isEmpty()) {
            throw new DagException(400, "DAG_VALIDATION_FAILED", "updates 不能为空");
        }

        Map<String, RescheduleUpdateItem> updateByTaskId = new LinkedHashMap<>();
        Map<String, LocalDate> requestedDateByTaskId = new LinkedHashMap<>();
        for (RescheduleUpdateItem item : updates) {
            if (item == null || trimToNull(item.taskId()) == null) {
                throw new DagException(400, "DAG_VALIDATION_FAILED", "每条重排记录必须提供 taskId");
            }
            String tid = item.taskId().trim();
            if (updateByTaskId.containsKey(tid)) {
                throw new DagException(400, "DAG_VALIDATION_FAILED", "updates 中包含重复的 taskId: " + tid);
            }
            LocalDate newDate = parseIsoDateStrict(item.scheduledFor(), "scheduledFor");
            updateByTaskId.put(tid, item);
            requestedDateByTaskId.put(tid, newDate);
        }

        try (Connection conn = dataSource.getConnection()) {
            ensureSchema(conn);
            conn.setAutoCommit(false);
            try {
                PlanRow plan = findPlan(conn, planId, true);
                if (plan == null) {
                    throw new DagException(404, "PLAN_NOT_FOUND", "农事规划不存在: " + planId);
                }
                authorizePlan(plan, actorId);

                List<TaskRow> planTasks = loadPlanTasks(conn, planId);
                List<EdgeRow> planEdges = loadPlanEdges(conn, planId);
                Map<String, TaskRow> taskById = new LinkedHashMap<>();
                for (TaskRow t : planTasks) {
                    taskById.put(t.taskId(), t);
                }

                // Validate every target task belongs to this plan and is unfinished
                for (String tid : updateByTaskId.keySet()) {
                    TaskRow task = taskById.get(tid);
                    if (task == null) {
                        throw new DagException(404, "TASK_NOT_IN_PLAN", "任务不属于该农事规划: " + tid);
                    }
                    String status = task.status() == null ? "" : task.status().toUpperCase(Locale.ROOT);
                    if ("COMPLETED".equals(status) || "CANCELLED".equals(status)) {
                        throw new DagException(409, "TASK_ALREADY_FINALIZED",
                                "任务 " + tid + " 状态为 " + status + "，无法顺延重排");
                    }
                }

                // Compute effective schedule dates across the plan to keep unlock_earliest_at synchronized
                Map<String, LocalDate> effectiveDateByTask = new HashMap<>();
                for (TaskRow t : planTasks) {
                    if (requestedDateByTaskId.containsKey(t.taskId())) {
                        effectiveDateByTask.put(t.taskId(), requestedDateByTaskId.get(t.taskId()));
                    } else if ("COMPLETED".equalsIgnoreCase(t.status()) && t.completedAt() != null) {
                        effectiveDateByTask.put(t.taskId(), t.completedAt().atZone(AGRONOMY_ZONE).toLocalDate());
                    } else {
                        LocalDate parsed = parseIsoDateLenient(t.scheduledFor());
                        if (parsed != null) effectiveDateByTask.put(t.taskId(), parsed);
                    }
                }

                Map<String, List<EdgeRow>> incomingByTask = new HashMap<>();
                for (EdgeRow e : planEdges) {
                    incomingByTask.computeIfAbsent(e.toTaskId(), k -> new ArrayList<>()).add(e);
                }

                Instant now = Instant.now();
                String actorStr = actorId == null ? "AgronomyDagGateService" : String.valueOf(actorId);
                List<Map<String, Object>> updatedTasks = new ArrayList<>();

                for (Map.Entry<String, RescheduleUpdateItem> entry : updateByTaskId.entrySet()) {
                    String tid = entry.getKey();
                    RescheduleUpdateItem item = entry.getValue();
                    TaskRow task = taskById.get(tid);
                    LocalDate newDate = requestedDateByTaskId.get(tid);
                    String newDateStr = newDate.toString();

                    Instant newUnlockEarliest = computeSynchronizedUnlockEarliest(
                            task, newDate, incomingByTask.getOrDefault(tid, List.of()), effectiveDateByTask);

                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE agent_operations_tasks SET scheduled_for=?, unlock_earliest_at=?, version=version+1, updated_at=? "
                                    + "WHERE task_id=? AND plan_id=?")) {
                        ps.setString(1, newDateStr);
                        if (newUnlockEarliest == null) ps.setNull(2, Types.TIMESTAMP);
                        else ps.setTimestamp(2, Timestamp.from(newUnlockEarliest));
                        ps.setTimestamp(3, Timestamp.from(now));
                        ps.setString(4, tid);
                        ps.setString(5, planId);
                        ps.executeUpdate();
                    }

                    String reason = trimToNull(item.reason()) != null ? item.reason().trim() : "气象预警一键顺延重排";
                    Map<String, Object> meta = new LinkedHashMap<>();
                    meta.put("planId", planId);
                    meta.put("nodeKey", task.planNodeKey());
                    meta.put("previousScheduledFor", task.scheduledFor());
                    meta.put("scheduledFor", newDateStr);
                    if (newUnlockEarliest != null) {
                        meta.put("unlockEarliestAt", newUnlockEarliest.toString());
                    }
                    insertTaskEvent(conn, tid, "WEATHER_RESCHEDULED", task.status(), task.status(),
                            actorStr, reason, json(meta), now);

                    Map<String, Object> summary = new LinkedHashMap<>();
                    summary.put("taskId", tid);
                    summary.put("planNodeKey", task.planNodeKey());
                    summary.put("title", task.title());
                    summary.put("status", task.status());
                    summary.put("previousScheduledFor", task.scheduledFor());
                    summary.put("scheduledFor", newDateStr);
                    summary.put("unlockEarliestAt", newUnlockEarliest == null ? null : newUnlockEarliest.toString());
                    summary.put("reason", reason);
                    updatedTasks.add(summary);
                }

                // Touch plan updated_at
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE agent_operation_plans SET updated_at=? WHERE plan_id=?")) {
                    ps.setTimestamp(1, Timestamp.from(now));
                    ps.setString(2, planId);
                    ps.executeUpdate();
                }

                conn.commit();

                Map<String, Object> response = new LinkedHashMap<>();
                response.put("planId", planId);
                response.put("updatedCount", updatedTasks.size());
                response.put("updatedTasks", updatedTasks);
                response.put("appliedAt", now.toString());
                return response;
            } catch (Exception ex) {
                rollback(conn);
                if (ex instanceof DagException de) throw de;
                throw new DagException(503, "OPERATIONS_PERSISTENCE_UNAVAILABLE", "应用气象顺延重排事务失败: " + ex.getMessage());
            } finally {
                resetAutoCommit(conn);
            }
        } catch (DagException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DagException(503, "OPERATIONS_PERSISTENCE_UNAVAILABLE", "应用气象顺延重排失败: " + ex.getMessage());
        }
    }

    private Instant computeSynchronizedUnlockEarliest(TaskRow task,
                                                      LocalDate newDate,
                                                      List<EdgeRow> incomingEdges,
                                                      Map<String, LocalDate> effectiveDateByTask) {
        Instant candidate = newDate.atStartOfDay(AGRONOMY_ZONE).toInstant();
        for (EdgeRow edge : incomingEdges) {
            LocalDate upDate = effectiveDateByTask.get(edge.fromTaskId());
            if (upDate != null) {
                Instant edgeMin = upDate.plusDays(edge.minDelayDays()).atStartOfDay(AGRONOMY_ZONE).toInstant();
                if (edgeMin.isAfter(candidate)) {
                    candidate = edgeMin;
                }
            }
        }
        return candidate;
    }

    private List<TaskRow> sortTasksTopologically(List<TaskRow> tasks, List<EdgeRow> edges) {
        Map<String, TaskRow> byId = new LinkedHashMap<>();
        Map<String, Integer> inDeg = new LinkedHashMap<>();
        Map<String, List<String>> adj = new LinkedHashMap<>();
        for (TaskRow t : tasks) {
            byId.put(t.taskId(), t);
            inDeg.put(t.taskId(), 0);
            adj.put(t.taskId(), new ArrayList<>());
        }
        for (EdgeRow e : edges) {
            if (byId.containsKey(e.fromTaskId()) && byId.containsKey(e.toTaskId())) {
                adj.get(e.fromTaskId()).add(e.toTaskId());
                inDeg.put(e.toTaskId(), inDeg.get(e.toTaskId()) + 1);
            }
        }
        Deque<String> q = new ArrayDeque<>();
        for (Map.Entry<String, Integer> entry : inDeg.entrySet()) {
            if (entry.getValue() == 0) q.addLast(entry.getKey());
        }
        List<TaskRow> ordered = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        while (!q.isEmpty()) {
            String cur = q.removeFirst();
            if (!visited.add(cur)) continue;
            ordered.add(byId.get(cur));
            for (String nxt : adj.get(cur)) {
                int rem = inDeg.get(nxt) - 1;
                inDeg.put(nxt, rem);
                if (rem == 0) q.addLast(nxt);
            }
        }
        for (TaskRow t : tasks) {
            if (visited.add(t.taskId())) ordered.add(t);
        }
        return ordered;
    }

    @SuppressWarnings("unchecked")
    private int extractConsecutiveRainDays(Map<String, Object> policyResult) {
        if (policyResult == null) return 0;
        Object snapObj = policyResult.get("weatherSnapshot");
        if (snapObj instanceof Map<?, ?> snap) {
            Object val = snap.get("consecutiveRainDays");
            if (val instanceof Number n) return n.intValue();
        }
        return 0;
    }

    @SuppressWarnings("unchecked")
    private boolean isPolicyRainy(Map<String, Object> policyResult) {
        if (policyResult == null) return false;
        Object snapObj = policyResult.get("weatherSnapshot");
        if (snapObj instanceof Map<?, ?> snap) {
            Object rain24 = snap.get("rainfall24h");
            if (rain24 instanceof Number n && n.doubleValue() >= 5.0) return true;
            Object prob24 = snap.get("rainProb24h");
            if (prob24 instanceof Number n && n.intValue() >= 70) return true;
            Object cond = snap.get("condition");
            if (cond != null) {
                String c = String.valueOf(cond).toLowerCase(Locale.ROOT);
                if (c.contains("雨") || c.contains("rain") || c.contains("storm") || c.contains("shower")) {
                    return true;
                }
            }
        }
        return false;
    }

    private LocalDate parseIsoDateStrict(String raw, String fieldName) {
        String v = trimToNull(raw);
        if (v == null) {
            throw new DagException(400, "DAG_VALIDATION_FAILED", fieldName + " 不能为空，格式需为 YYYY-MM-DD");
        }
        try {
            return LocalDate.parse(v.length() >= 10 ? v.substring(0, 10) : v);
        } catch (DateTimeParseException ex) {
            throw new DagException(400, "DAG_VALIDATION_FAILED", fieldName + " 日期格式无效（需 YYYY-MM-DD）: " + v);
        }
    }

    private LocalDate parseIsoDateLenient(String raw) {
        String v = trimToNull(raw);
        if (v == null) return null;
        try {
            return LocalDate.parse(v.length() >= 10 ? v.substring(0, 10) : v);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    // ==================== Completion Callback & Daily 06:30 Scheduled Sweep ====================

    @EventListener
    public void handleTaskCompleted(OperationsTaskCompletedEvent event) {
        if (event == null || trimToNull(event.taskId()) == null) return;
        Instant completedAt = event.completedAt() == null ? Instant.now() : event.completedAt();
        onTaskCompleted(event.taskId(), completedAt);
    }

    /**
     * Triggered after an upstream task transitions to COMPLETED.
     * Computes {@code unlock_earliest_at = completedAt + minDelayDays} for each downstream
     * task, and immediately transitions eligible BLOCKED downstream tasks to OPEN when
     * all upstreams are COMPLETED, {@code now >= unlock_earliest_at}, and all gates pass.
     */
    public List<String> onTaskCompleted(String taskId, Instant completedAt) {
        if (dataSource == null || trimToNull(taskId) == null) {
            return List.of();
        }
        Instant effectiveCompletedAt = completedAt == null ? Instant.now() : completedAt;
        List<String> unlocked = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            ensureSchema(conn);
            List<EdgeRow> outgoing = loadOutgoingEdges(conn, taskId);
            if (outgoing.isEmpty()) {
                return List.of();
            }

            Set<String> affectedPlanIds = new LinkedHashSet<>();
            Instant now = Instant.now();
            for (EdgeRow edge : outgoing) {
                affectedPlanIds.add(edge.planId());
                Instant candidateUnlock = effectiveCompletedAt.plus(edge.minDelayDays(), ChronoUnit.DAYS);
                updateUnlockEarliestAt(conn, edge.toTaskId(), candidateUnlock, now);
            }

            for (String planId : affectedPlanIds) {
                Map<String, Object> eval = reevaluatePlanGatesInternal(planId, null, true);
                Object unlockedObj = eval.get("unlockedTaskIds");
                if (unlockedObj instanceof List<?> list) {
                    for (Object id : list) {
                        if (id != null) unlocked.add(String.valueOf(id));
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("onTaskCompleted gate evaluation failed for taskId={}: {}", taskId, ex.getMessage());
        }
        return unlocked;
    }

    /**
     * Daily 06:30 Asia/Shanghai gate sweep across all ACTIVE plans with BLOCKED tasks.
     */
    @Scheduled(cron = "0 30 6 * * *", zone = "Asia/Shanghai")
    public void scheduledDailyGateSweep() {
        if (dataSource == null) return;
        try (Connection conn = dataSource.getConnection()) {
            ensureSchema(conn);
            List<String> activePlanIds = new ArrayList<>();
            String sql = "SELECT DISTINCT p.plan_id FROM agent_operation_plans p "
                    + "INNER JOIN agent_operations_tasks t ON t.plan_id = p.plan_id "
                    + "WHERE p.status = 'ACTIVE' AND t.status = 'BLOCKED'";
            try (PreparedStatement ps = conn.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    activePlanIds.add(rs.getString("plan_id"));
                }
            }
            for (String planId : activePlanIds) {
                try {
                    Map<String, Object> res = reevaluatePlanGatesInternal(planId, null, true);
                    log.info("Daily 06:30 DAG gate sweep planId={} unlocked={}", planId, res.get("unlockedTaskIds"));
                } catch (Exception ex) {
                    log.warn("Daily 06:30 DAG gate sweep failed for planId={}: {}", planId, ex.getMessage());
                }
            }
        } catch (Exception ex) {
            log.warn("Daily 06:30 DAG gate sweep skipped due to error: {}", ex.getMessage());
        }
    }

    // ==================== Internal Gate Evaluation Engine ====================

    private Map<String, Object> reevaluatePlanGatesInternal(String planId, Long actorId, boolean systemSweep) {
        try (Connection conn = dataSource.getConnection()) {
            ensureSchema(conn);
            PlanRow plan = findPlan(conn, planId, false);
            if (plan == null) {
                throw new DagException(404, "PLAN_NOT_FOUND", "农事规划不存在: " + planId);
            }
            if (!systemSweep) {
                authorizePlan(plan, actorId);
            }

            Map<String, Object> policyResult = evaluatePolicySafely(plan);
            String sprayWindow = policyResult == null ? "OPTIMAL"
                    : String.valueOf(policyResult.getOrDefault("todaySprayWindow", "OPTIMAL"));
            String sprayWindowReason = policyResult == null ? "未检测到气象阻断"
                    : String.valueOf(policyResult.getOrDefault("sprayWindowReason", "气象条件允许"));
            List<String> memoryAlerts = extractStringList(policyResult == null ? null : policyResult.get("memoryAlerts"));

            List<TaskRow> planTasks = loadPlanTasks(conn, planId);
            Map<String, TaskRow> taskById = new LinkedHashMap<>();
            for (TaskRow t : planTasks) {
                taskById.put(t.taskId(), t);
            }
            List<EdgeRow> planEdges = loadPlanEdges(conn, planId);
            Map<String, List<EdgeRow>> incomingByTask = new HashMap<>();
            for (EdgeRow e : planEdges) {
                incomingByTask.computeIfAbsent(e.toTaskId(), k -> new ArrayList<>()).add(e);
            }

            Instant now = Instant.now();
            int evaluatedCount = 0;
            List<String> unlockedTaskIds = new ArrayList<>();
            List<String> stillBlockedTaskIds = new ArrayList<>();
            List<Map<String, Object>> taskSummaries = new ArrayList<>();

            for (TaskRow task : planTasks) {
                if (!"BLOCKED".equalsIgnoreCase(task.status())) {
                    continue;
                }
                evaluatedCount++;
                List<EdgeRow> incoming = incomingByTask.getOrDefault(task.taskId(), List.of());

                boolean allUpstreamsCompleted = true;
                List<String> pendingUpstreams = new ArrayList<>();
                Instant computedEarliest = task.unlockEarliestAt();

                for (EdgeRow edge : incoming) {
                    TaskRow upstream = taskById.get(edge.fromTaskId());
                    if (upstream == null || !"COMPLETED".equalsIgnoreCase(upstream.status())) {
                        allUpstreamsCompleted = false;
                        pendingUpstreams.add(upstream == null ? edge.fromTaskId() : upstream.planNodeKey());
                    } else if (upstream.completedAt() != null) {
                        Instant candidate = upstream.completedAt().plus(edge.minDelayDays(), ChronoUnit.DAYS);
                        if (computedEarliest == null || candidate.isAfter(computedEarliest)) {
                            computedEarliest = candidate;
                        }
                    }
                }

                if (computedEarliest != null && !computedEarliest.equals(task.unlockEarliestAt())) {
                    updateUnlockEarliestAt(conn, task.taskId(), computedEarliest, now);
                }

                boolean delaySatisfied = computedEarliest == null || !now.isBefore(computedEarliest);

                // Evaluate all gate checks attached to this task
                List<GateRow> gates = loadTaskGates(conn, task.taskId());
                boolean allGatesPassed = true;
                List<String> gateBlockReasons = new ArrayList<>();

                for (GateRow gate : gates) {
                    GateEvalOutcome outcome = evaluateSingleGate(gate, sprayWindow, sprayWindowReason, memoryAlerts);
                    updateGateCheck(conn, gate.gateId(), outcome.passed() ? "PASSED" : "BLOCKED", outcome.reason(), now);
                    if (!outcome.passed()) {
                        allGatesPassed = false;
                        gateBlockReasons.add(gate.gateType() + ": " + outcome.reason());
                    }
                }

                boolean canUnlock = allUpstreamsCompleted && delaySatisfied && allGatesPassed;
                String newTaskStatus = task.status();
                String newGateStatus;
                String summaryReason;

                if (canUnlock) {
                    boolean transitioned = unlockTaskRow(conn, task.taskId(), now);
                    if (transitioned) {
                        Map<String, Object> meta = new LinkedHashMap<>();
                        meta.put("planId", planId);
                        meta.put("nodeKey", task.planNodeKey());
                        meta.put("sprayWindow", sprayWindow);
                        if (computedEarliest != null) meta.put("unlockEarliestAt", computedEarliest.toString());
                        meta.put("trigger", systemSweep ? "AUTO_GATE_SWEEP" : "MANUAL_REEVALUATE");
                        insertTaskEvent(conn, task.taskId(), "TASK_UNLOCKED", "BLOCKED", "OPEN",
                                systemSweep ? "AgronomyDagGateService" : String.valueOf(actorId),
                                "前置任务、安全间隔期与气象门控均已满足，任务自动解锁为 OPEN",
                                json(meta), now);
                        unlockedTaskIds.add(task.taskId());
                        newTaskStatus = "OPEN";
                        newGateStatus = "READY";
                        summaryReason = "已满足解锁条件，自动流转为 OPEN";
                    } else {
                        newGateStatus = "READY";
                        summaryReason = "任务状态已被并发更新";
                    }
                } else {
                    stillBlockedTaskIds.add(task.taskId());
                    List<String> reasons = new ArrayList<>();
                    if (!allUpstreamsCompleted) {
                        reasons.add("等待前置节点完工: " + String.join(", ", pendingUpstreams));
                    }
                    if (!delaySatisfied && computedEarliest != null) {
                        reasons.add("未到达最小间隔解锁时间: " + computedEarliest);
                    }
                    reasons.addAll(gateBlockReasons);
                    newGateStatus = !allUpstreamsCompleted ? "WAITING_UPSTREAM"
                            : !delaySatisfied ? "WAITING_DELAY" : "GATE_BLOCKED";
                    summaryReason = String.join("；", reasons);
                    updateTaskGateStatus(conn, task.taskId(), newGateStatus, now);
                }

                Map<String, Object> item = new LinkedHashMap<>();
                item.put("taskId", task.taskId());
                item.put("planNodeKey", task.planNodeKey());
                item.put("title", task.title());
                item.put("status", newTaskStatus);
                item.put("gateStatus", newGateStatus);
                item.put("unlockEarliestAt", computedEarliest == null ? null : computedEarliest.toString());
                item.put("reason", summaryReason);
                taskSummaries.add(item);
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("planId", planId);
            result.put("evaluatedCount", evaluatedCount);
            result.put("unlockedTaskIds", unlockedTaskIds);
            result.put("stillBlockedTaskIds", stillBlockedTaskIds);
            result.put("todaySprayWindow", sprayWindow);
            result.put("sprayWindowReason", sprayWindowReason);
            result.put("tasks", taskSummaries);
            result.put("checkedAt", now.toString());
            return result;
        } catch (DagException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DagException(503, "OPERATIONS_PERSISTENCE_UNAVAILABLE", "重算农事规划门控失败: " + ex.getMessage());
        }
    }

    private GateEvalOutcome evaluateSingleGate(GateRow gate, String sprayWindow, String sprayWindowReason, List<String> memoryAlerts) {
        String type = gate.gateType() == null ? "" : gate.gateType().trim().toUpperCase(Locale.ROOT);
        if ("WEATHER_WINDOW".equals(type)) {
            if ("AVOID".equalsIgnoreCase(sprayWindow)) {
                return new GateEvalOutcome(false, "气象窗口阻断(" + sprayWindow + "): " + sprayWindowReason);
            }
            return new GateEvalOutcome(true, "气象窗口通过(" + sprayWindow + "): " + sprayWindowReason);
        }
        if ("SPRAY_CLEARANCE".equals(type)) {
            if ("AVOID".equalsIgnoreCase(sprayWindow)) {
                return new GateEvalOutcome(false, "施药气象禁喷(" + sprayWindow + "): " + sprayWindowReason);
            }
            for (String alert : memoryAlerts) {
                if (alert != null && (alert.contains("高危预警") || alert.contains("严禁混用") || alert.contains("采前红线"))) {
                    return new GateEvalOutcome(false, "施药安全红线阻断: " + alert);
                }
            }
            return new GateEvalOutcome(true, "施药安全与混配/PHI 红线校验通过");
        }
        return new GateEvalOutcome(true, "门控 " + type + " 已通过");
    }

    private Map<String, Object> evaluatePolicySafely(PlanRow plan) {
        if (policyEngineService == null || plan.farmId() == null) {
            return null;
        }
        try {
            return policyEngineService.evaluateFarmPolicy(plan.farmId(), plan.cropCode(), plan.ownerUserId());
        } catch (Exception ex) {
            log.warn("Policy evaluation fallback for planId={}: {}", plan.planId(), ex.getMessage());
            return null;
        }
    }

    // ==================== Schema & JDBC Helpers ====================

    public void ensureSchema(Connection conn) throws SQLException {
        if (schemaChecked) return;
        synchronized (this) {
            if (schemaChecked) return;
            try (Statement s = conn.createStatement()) {
                s.execute("CREATE TABLE IF NOT EXISTS agent_operation_plans ("
                        + "plan_id VARCHAR(80) PRIMARY KEY,"
                        + "farm_id INT NULL,"
                        + "field_id VARCHAR(100) NULL,"
                        + "crop_code VARCHAR(64) NULL,"
                        + "title VARCHAR(255) NOT NULL,"
                        + "scenario_code VARCHAR(64) NULL,"
                        + "status VARCHAR(32) NOT NULL DEFAULT 'DRAFT',"
                        + "agent_run_id VARCHAR(100) NULL,"
                        + "dag_dsl_json LONGTEXT NULL,"
                        + "owner_user_id BIGINT NULL,"
                        + "created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),"
                        + "updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),"
                        + "INDEX idx_op_plans_owner (owner_user_id),"
                        + "INDEX idx_op_plans_status (status),"
                        + "INDEX idx_op_plans_farm (farm_id)"
                        + ") DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci");
                s.execute("CREATE TABLE IF NOT EXISTS agent_operation_plan_edges ("
                        + "edge_id VARCHAR(80) PRIMARY KEY,"
                        + "plan_id VARCHAR(80) NOT NULL,"
                        + "from_task_id VARCHAR(80) NOT NULL,"
                        + "to_task_id VARCHAR(80) NOT NULL,"
                        + "edge_type VARCHAR(32) NOT NULL DEFAULT 'FINISH_TO_START',"
                        + "min_delay_days INT NOT NULL DEFAULT 0,"
                        + "max_delay_days INT NULL,"
                        + "condition_expr VARCHAR(512) NULL,"
                        + "created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),"
                        + "INDEX idx_op_edges_plan (plan_id),"
                        + "INDEX idx_op_edges_from (from_task_id),"
                        + "INDEX idx_op_edges_to (to_task_id)"
                        + ") DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci");
                s.execute("CREATE TABLE IF NOT EXISTS agent_operation_gate_checks ("
                        + "gate_id VARCHAR(80) PRIMARY KEY,"
                        + "task_id VARCHAR(80) NOT NULL,"
                        + "gate_type VARCHAR(48) NOT NULL,"
                        + "gate_config_json TEXT NULL,"
                        + "gate_status VARCHAR(24) NOT NULL DEFAULT 'PENDING',"
                        + "last_reason TEXT NULL,"
                        + "checked_at TIMESTAMP(3) NULL,"
                        + "INDEX idx_op_gates_task (task_id),"
                        + "INDEX idx_op_gates_status (gate_status)"
                        + ") DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci");
                alterTaskColumn(s, "plan_id VARCHAR(80) NULL");
                alterTaskColumn(s, "plan_node_key VARCHAR(64) NULL");
                alterTaskColumn(s, "gate_status VARCHAR(24) NULL DEFAULT 'READY'");
                alterTaskColumn(s, "unlock_earliest_at TIMESTAMP(3) NULL");
            }
            schemaChecked = true;
        }
    }

    private void alterTaskColumn(Statement s, String def) {
        try {
            s.execute("ALTER TABLE agent_operations_tasks ADD COLUMN " + def);
        } catch (SQLException ignored) {
            // Column already exists
        }
    }

    private Map<String, Object> hydratePlan(Connection conn, PlanRow plan) throws Exception {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("planId", plan.planId());
        map.put("farmId", plan.farmId());
        map.put("fieldId", plan.fieldId());
        map.put("cropCode", plan.cropCode());
        map.put("title", plan.title());
        map.put("scenarioCode", plan.scenarioCode());
        map.put("status", plan.status());
        map.put("agentRunId", plan.agentRunId());
        map.put("ownerUserId", plan.ownerUserId());
        map.put("createdAt", plan.createdAt() == null ? null : plan.createdAt().toString());
        map.put("updatedAt", plan.updatedAt() == null ? null : plan.updatedAt().toString());

        List<TaskRow> tasks = loadPlanTasks(conn, plan.planId());
        List<EdgeRow> edges = loadPlanEdges(conn, plan.planId());

        if (tasks.isEmpty() && "DRAFT".equalsIgnoreCase(plan.status())) {
            List<DagNodeSpec> dslNodes = parseDslNodes(plan.dagDslJson());
            List<Map<String, Object>> draftNodes = new ArrayList<>();
            List<Map<String, Object>> draftEdges = new ArrayList<>();
            for (DagNodeSpec node : dslNodes) {
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("nodeKey", node.nodeKey());
                n.put("title", node.title());
                n.put("detail", node.detail());
                n.put("taskType", node.taskType());
                n.put("priority", node.priority());
                n.put("scheduledFor", node.scheduledFor());
                n.put("expectedStatus", node.dependsOn().isEmpty() ? "READY" : "BLOCKED");
                n.put("gates", node.gates());
                draftNodes.add(n);
                for (DagDependencySpec dep : node.dependsOn()) {
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("fromNodeKey", dep.from());
                    e.put("toNodeKey", node.nodeKey());
                    e.put("edgeType", dep.edgeType());
                    e.put("minDelayDays", dep.minDelayDays());
                    e.put("maxDelayDays", dep.maxDelayDays());
                    e.put("conditionExpr", dep.conditionExpr());
                    draftEdges.add(e);
                }
            }
            map.put("tasks", draftNodes);
            map.put("edges", draftEdges);
            map.put("gates", List.of());
            return map;
        }

        List<Map<String, Object>> taskList = new ArrayList<>();
        List<Map<String, Object>> allGates = new ArrayList<>();
        Map<String, String> taskIdToNodeKey = new HashMap<>();
        for (TaskRow t : tasks) {
            taskIdToNodeKey.put(t.taskId(), t.planNodeKey());
            List<GateRow> gates = loadTaskGates(conn, t.taskId());
            List<Map<String, Object>> gateMaps = gates.stream().map(g -> gateRowToMap(g, t.planNodeKey())).toList();
            allGates.addAll(gateMaps);

            Map<String, Object> tm = new LinkedHashMap<>();
            tm.put("taskId", t.taskId());
            tm.put("planNodeKey", t.planNodeKey());
            tm.put("title", t.title());
            tm.put("detail", t.goal());
            tm.put("fieldId", t.fieldId());
            tm.put("status", t.status());
            tm.put("priority", t.priority());
            tm.put("scheduledFor", t.scheduledFor());
            tm.put("gateStatus", t.gateStatus());
            tm.put("unlockEarliestAt", t.unlockEarliestAt() == null ? null : t.unlockEarliestAt().toString());
            tm.put("completedAt", t.completedAt() == null ? null : t.completedAt().toString());
            tm.put("version", t.version());
            tm.put("gates", gateMaps);
            taskList.add(tm);
        }

        List<Map<String, Object>> edgeList = edges.stream().map(e -> {
            Map<String, Object> em = new LinkedHashMap<>();
            em.put("edgeId", e.edgeId());
            em.put("planId", e.planId());
            em.put("fromTaskId", e.fromTaskId());
            em.put("toTaskId", e.toTaskId());
            em.put("fromNodeKey", taskIdToNodeKey.get(e.fromTaskId()));
            em.put("toNodeKey", taskIdToNodeKey.get(e.toTaskId()));
            em.put("edgeType", e.edgeType());
            em.put("minDelayDays", e.minDelayDays());
            em.put("maxDelayDays", e.maxDelayDays());
            em.put("conditionExpr", e.conditionExpr());
            return em;
        }).toList();

        map.put("tasks", taskList);
        map.put("edges", edgeList);
        map.put("gates", allGates);
        return map;
    }

    private PlanRow findPlan(Connection conn, String planId, boolean forUpdate) throws SQLException {
        String sql = "SELECT plan_id,farm_id,field_id,crop_code,title,scenario_code,status,agent_run_id,dag_dsl_json,owner_user_id,created_at,updated_at "
                + "FROM agent_operation_plans WHERE plan_id=?" + (forUpdate ? " FOR UPDATE" : "");
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, planId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readPlanRow(rs) : null;
            }
        }
    }

    private PlanRow readPlanRow(ResultSet rs) throws SQLException {
        Integer farmId = rs.getObject("farm_id") == null ? null : rs.getInt("farm_id");
        Long ownerUserId = rs.getObject("owner_user_id") == null ? null : rs.getLong("owner_user_id");
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp updated = rs.getTimestamp("updated_at");
        return new PlanRow(
                rs.getString("plan_id"),
                farmId,
                rs.getString("field_id"),
                rs.getString("crop_code"),
                rs.getString("title"),
                rs.getString("scenario_code"),
                rs.getString("status"),
                rs.getString("agent_run_id"),
                rs.getString("dag_dsl_json"),
                ownerUserId,
                created == null ? null : created.toInstant(),
                updated == null ? null : updated.toInstant()
        );
    }

    private List<TaskRow> loadPlanTasks(Connection conn, String planId) throws SQLException {
        List<TaskRow> list = new ArrayList<>();
        String sql = "SELECT task_id,plan_id,plan_node_key,title,field_id,status,priority,scheduled_for,goal,gate_status,unlock_earliest_at,completed_at,version "
                + "FROM agent_operations_tasks WHERE plan_id=? ORDER BY created_at ASC, task_id ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, planId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Timestamp unlockTs = rs.getTimestamp("unlock_earliest_at");
                    Timestamp compTs = rs.getTimestamp("completed_at");
                    list.add(new TaskRow(
                            rs.getString("task_id"),
                            rs.getString("plan_id"),
                            rs.getString("plan_node_key"),
                            rs.getString("title"),
                            rs.getString("field_id"),
                            rs.getString("status"),
                            rs.getString("priority"),
                            rs.getString("scheduled_for"),
                            rs.getString("goal"),
                            rs.getString("gate_status"),
                            unlockTs == null ? null : unlockTs.toInstant(),
                            compTs == null ? null : compTs.toInstant(),
                            rs.getLong("version")
                    ));
                }
            }
        }
        return list;
    }

    private List<EdgeRow> loadPlanEdges(Connection conn, String planId) throws SQLException {
        List<EdgeRow> list = new ArrayList<>();
        String sql = "SELECT edge_id,plan_id,from_task_id,to_task_id,edge_type,min_delay_days,max_delay_days,condition_expr "
                + "FROM agent_operation_plan_edges WHERE plan_id=? ORDER BY created_at ASC";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, planId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Integer maxDelay = rs.getObject("max_delay_days") == null ? null : rs.getInt("max_delay_days");
                    list.add(new EdgeRow(
                            rs.getString("edge_id"),
                            rs.getString("plan_id"),
                            rs.getString("from_task_id"),
                            rs.getString("to_task_id"),
                            rs.getString("edge_type"),
                            rs.getInt("min_delay_days"),
                            maxDelay,
                            rs.getString("condition_expr")
                    ));
                }
            }
        }
        return list;
    }

    private List<EdgeRow> loadOutgoingEdges(Connection conn, String fromTaskId) throws SQLException {
        List<EdgeRow> list = new ArrayList<>();
        String sql = "SELECT edge_id,plan_id,from_task_id,to_task_id,edge_type,min_delay_days,max_delay_days,condition_expr "
                + "FROM agent_operation_plan_edges WHERE from_task_id=?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, fromTaskId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Integer maxDelay = rs.getObject("max_delay_days") == null ? null : rs.getInt("max_delay_days");
                    list.add(new EdgeRow(
                            rs.getString("edge_id"),
                            rs.getString("plan_id"),
                            rs.getString("from_task_id"),
                            rs.getString("to_task_id"),
                            rs.getString("edge_type"),
                            rs.getInt("min_delay_days"),
                            maxDelay,
                            rs.getString("condition_expr")
                    ));
                }
            }
        }
        return list;
    }

    private List<GateRow> loadTaskGates(Connection conn, String taskId) throws SQLException {
        List<GateRow> list = new ArrayList<>();
        String sql = "SELECT gate_id,task_id,gate_type,gate_config_json,gate_status,last_reason,checked_at "
                + "FROM agent_operation_gate_checks WHERE task_id=?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Timestamp checkedTs = rs.getTimestamp("checked_at");
                    list.add(new GateRow(
                            rs.getString("gate_id"),
                            rs.getString("task_id"),
                            rs.getString("gate_type"),
                            rs.getString("gate_config_json"),
                            rs.getString("gate_status"),
                            rs.getString("last_reason"),
                            checkedTs == null ? null : checkedTs.toInstant()
                    ));
                }
            }
        }
        return list;
    }

    private void insertPlanTask(Connection conn, String taskId, String actionId, String title, String fieldId,
                                String agentRunId, String status, String priority, String actorStr, Instant now,
                                Long ownerUserId, String detail, String scheduledFor, String planId,
                                String planNodeKey, String gateStatus) throws SQLException {
        String sql = "INSERT INTO agent_operations_tasks "
                + "(task_id,action_id,title,field_id,diagnosis_id,recommendation_id,agent_run_id,status,priority,"
                + "source,created_from,created_by,evidence_ids,approved_by,approved_at,created_at,updated_at,"
                + "owner_user_id,version,goal,scheduled_for,plan_id,plan_node_key,gate_status,unlock_earliest_at) "
                + "VALUES (?,?,?,?,NULL,NULL,?,?,?,?,?,?,?,?,?,?,?,?,0,?,?,?,?,?,NULL)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, taskId);
            ps.setString(i++, actionId);
            ps.setString(i++, title);
            ps.setString(i++, fieldId);
            ps.setString(i++, agentRunId);
            ps.setString(i++, status);
            ps.setString(i++, priority);
            ps.setString(i++, "dag_plan");
            ps.setString(i++, "AGRONOMY_DAG_PLAN");
            ps.setString(i++, actorStr);
            ps.setString(i++, "[]");
            ps.setString(i++, actorStr);
            ps.setString(i++, now.toString());
            ps.setString(i++, now.toString());
            ps.setTimestamp(i++, Timestamp.from(now));
            setNullableLong(ps, i++, ownerUserId);
            ps.setString(i++, detail);
            ps.setString(i++, scheduledFor);
            ps.setString(i++, planId);
            ps.setString(i++, planNodeKey);
            ps.setString(i++, gateStatus);
            ps.executeUpdate();
        }
    }

    private void insertEdge(Connection conn, String edgeId, String planId, String fromTaskId, String toTaskId,
                            String edgeType, int minDelayDays, Integer maxDelayDays, String conditionExpr,
                            Instant now) throws SQLException {
        String sql = "INSERT INTO agent_operation_plan_edges "
                + "(edge_id,plan_id,from_task_id,to_task_id,edge_type,min_delay_days,max_delay_days,condition_expr,created_at) "
                + "VALUES (?,?,?,?,?,?,?,?,?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, edgeId);
            ps.setString(2, planId);
            ps.setString(3, fromTaskId);
            ps.setString(4, toTaskId);
            ps.setString(5, edgeType);
            ps.setInt(6, minDelayDays);
            setNullableInt(ps, 7, maxDelayDays);
            ps.setString(8, conditionExpr);
            ps.setTimestamp(9, Timestamp.from(now));
            ps.executeUpdate();
        }
    }

    private void insertGateCheck(Connection conn, String gateId, String taskId, String gateType, String configJson,
                                 String gateStatus, String lastReason, Instant checkedAt) throws SQLException {
        String sql = "INSERT INTO agent_operation_gate_checks "
                + "(gate_id,task_id,gate_type,gate_config_json,gate_status,last_reason,checked_at) "
                + "VALUES (?,?,?,?,?,?,?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, gateId);
            ps.setString(2, taskId);
            ps.setString(3, gateType);
            ps.setString(4, configJson);
            ps.setString(5, gateStatus);
            ps.setString(6, lastReason);
            if (checkedAt == null) ps.setNull(7, Types.TIMESTAMP);
            else ps.setTimestamp(7, Timestamp.from(checkedAt));
            ps.executeUpdate();
        }
    }

    private void updateGateCheck(Connection conn, String gateId, String gateStatus, String reason, Instant checkedAt) throws SQLException {
        String sql = "UPDATE agent_operation_gate_checks SET gate_status=?, last_reason=?, checked_at=? WHERE gate_id=?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, gateStatus);
            ps.setString(2, reason);
            ps.setTimestamp(3, Timestamp.from(checkedAt));
            ps.setString(4, gateId);
            ps.executeUpdate();
        }
    }

    private void updateUnlockEarliestAt(Connection conn, String taskId, Instant candidateUnlock, Instant now) throws SQLException {
        Instant existing = null;
        try (PreparedStatement ps = conn.prepareStatement("SELECT unlock_earliest_at FROM agent_operations_tasks WHERE task_id=?")) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    Timestamp ts = rs.getTimestamp(1);
                    if (ts != null) existing = ts.toInstant();
                }
            }
        }
        Instant effective = (existing == null || candidateUnlock.isAfter(existing)) ? candidateUnlock : existing;
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE agent_operations_tasks SET unlock_earliest_at=?, updated_at=? WHERE task_id=?")) {
            ps.setTimestamp(1, Timestamp.from(effective));
            ps.setTimestamp(2, Timestamp.from(now));
            ps.setString(3, taskId);
            ps.executeUpdate();
        }
    }

    private void updateTaskGateStatus(Connection conn, String taskId, String gateStatus, Instant now) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE agent_operations_tasks SET gate_status=?, updated_at=? WHERE task_id=?")) {
            ps.setString(1, gateStatus);
            ps.setTimestamp(2, Timestamp.from(now));
            ps.setString(3, taskId);
            ps.executeUpdate();
        }
    }

    private boolean unlockTaskRow(Connection conn, String taskId, Instant now) throws SQLException {
        String sql = "UPDATE agent_operations_tasks SET status='OPEN', gate_status='READY', updated_at=?, version=version+1 "
                + "WHERE task_id=? AND status='BLOCKED'";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(now));
            ps.setString(2, taskId);
            return ps.executeUpdate() == 1;
        }
    }

    private void insertTaskEvent(Connection conn, String taskId, String eventType, String fromStatus, String toStatus,
                                 String actor, String reason, String metadataJson, Instant at) throws SQLException {
        String sql = "INSERT INTO operations_task_events "
                + "(event_id,task_id,event_type,from_status,to_status,actor,reason,metadata_json,created_at) "
                + "VALUES (?,?,?,?,?,?,?,?,?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, "event-" + UUID.randomUUID());
            ps.setString(2, taskId);
            ps.setString(3, eventType);
            ps.setString(4, fromStatus);
            ps.setString(5, toStatus);
            ps.setString(6, actor == null ? "AgronomyDagGateService" : actor);
            ps.setString(7, reason);
            ps.setString(8, metadataJson == null ? "{}" : metadataJson);
            ps.setTimestamp(9, Timestamp.from(at));
            ps.executeUpdate();
        }
    }

    private Map<String, Object> validatedNodeToMap(ValidatedNode vn) {
        DagNodeSpec n = vn.node();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("nodeKey", n.nodeKey());
        m.put("title", n.title());
        m.put("detail", n.detail());
        m.put("taskType", n.taskType());
        m.put("priority", n.priority());
        m.put("scheduledFor", n.scheduledFor());
        if (n.fieldId() != null) m.put("fieldId", n.fieldId());
        m.put("expectedStatus", vn.expectedStatus());
        m.put("dependsOn", n.dependsOn());
        m.put("gates", n.gates());
        return m;
    }

    private Map<String, Object> gateRowToMap(GateRow g, String nodeKey) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("gateId", g.gateId());
        m.put("taskId", g.taskId());
        if (nodeKey != null) m.put("nodeKey", nodeKey);
        m.put("gateType", g.gateType());
        m.put("gateConfigJson", g.gateConfigJson());
        m.put("gateStatus", g.gateStatus());
        m.put("lastReason", g.lastReason());
        m.put("checkedAt", g.checkedAt() == null ? null : g.checkedAt().toString());
        return m;
    }

    private String serializeDsl(List<ValidatedNode> nodes) {
        List<DagNodeSpec> specs = nodes.stream().map(ValidatedNode::node).toList();
        return json(specs);
    }

    private List<DagNodeSpec> parseDslNodes(String dslJson) {
        if (trimToNull(dslJson) == null) {
            return List.of();
        }
        try {
            return objectMapper.readValue(dslJson, new TypeReference<List<DagNodeSpec>>() {});
        } catch (Exception ex) {
            throw new DagException(500, "DAG_DSL_CORRUPTED", "无法解析农事规划 DAG DSL: " + ex.getMessage());
        }
    }

    private void authorizePlan(PlanRow plan, Long actorId) {
        if (plan.ownerUserId() != null && (actorId == null || !plan.ownerUserId().equals(actorId))) {
            throw new DagException(403, "FORBIDDEN", "无权操作该农事规划");
        }
    }

    private void requireDataSource() {
        if (dataSource == null) {
            throw new DagException(503, "OPERATIONS_PERSISTENCE_UNAVAILABLE", "Operations 数据库不可用");
        }
    }

    private List<String> extractStringList(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            if (o != null) out.add(String.valueOf(o));
        }
        return out;
    }

    private static String normalizeTaskType(String raw) {
        String v = trimToNull(raw);
        if (v == null) return "OTHER";
        return v.toUpperCase(Locale.ROOT);
    }

    private static String normalizePriority(String raw) {
        String v = trimToNull(raw);
        if (v == null) return "MEDIUM";
        String up = v.toUpperCase(Locale.ROOT);
        return Set.of("HIGH", "MEDIUM", "LOW").contains(up) ? up : "MEDIUM";
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private void setNullableInt(PreparedStatement ps, int idx, Integer val) throws SQLException {
        if (val == null) ps.setNull(idx, Types.INTEGER);
        else ps.setInt(idx, val);
    }

    private void setNullableLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) ps.setNull(idx, Types.BIGINT);
        else ps.setLong(idx, val);
    }

    private String json(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private void rollback(Connection conn) {
        try { conn.rollback(); } catch (SQLException ignored) {}
    }

    private void resetAutoCommit(Connection conn) {
        try { conn.setAutoCommit(true); } catch (SQLException ignored) {}
    }

    // ==================== DTO / Domain Records ====================

    public record PlanDraftCommand(
            Integer farmId,
            String fieldId,
            String cropCode,
            String title,
            String scenarioCode,
            String agentRunId,
            List<DagNodeSpec> nodes
    ) {}

    public record DagNodeSpec(
            String nodeKey,
            String title,
            String detail,
            String taskType,
            String priority,
            String scheduledFor,
            String fieldId,
            List<DagDependencySpec> dependsOn,
            List<DagGateSpec> gates
    ) {}

    public record DagDependencySpec(
            String from,
            String edgeType,
            Integer minDelayDays,
            Integer maxDelayDays,
            String conditionExpr
    ) {}

    public record DagGateSpec(
            String gateType,
            Map<String, Object> config
    ) {}

    public record WeatherRescheduleSuggestCommand(
            String forceRainDate,
            Integer shiftDays
    ) {}

    public record RescheduleUpdateItem(
            String taskId,
            String scheduledFor,
            String reason
    ) {}

    public record NodeOverride(
            String nodeKey,
            String title,
            String detail,
            String priority,
            String scheduledFor
    ) {}

    public record ValidatedNode(DagNodeSpec node, String expectedStatus) {}

    public record DagValidationResult(List<String> topoOrder, List<ValidatedNode> nodes) {}

    private record PlanRow(String planId, Integer farmId, String fieldId, String cropCode, String title,
                           String scenarioCode, String status, String agentRunId, String dagDslJson,
                           Long ownerUserId, Instant createdAt, Instant updatedAt) {}

    private record TaskRow(String taskId, String planId, String planNodeKey, String title, String fieldId,
                           String status, String priority, String scheduledFor, String goal, String gateStatus,
                           Instant unlockEarliestAt, Instant completedAt, long version) {}

    private record EdgeRow(String edgeId, String planId, String fromTaskId, String toTaskId, String edgeType,
                           int minDelayDays, Integer maxDelayDays, String conditionExpr) {}

    private record GateRow(String gateId, String taskId, String gateType, String gateConfigJson,
                           String gateStatus, String lastReason, Instant checkedAt) {}

    private record GateEvalOutcome(boolean passed, String reason) {}

    public static class DagException extends RuntimeException {
        private final int httpStatus;
        private final String code;

        public DagException(int httpStatus, String code, String message) {
            super(message);
            this.httpStatus = httpStatus;
            this.code = code;
        }

        public int getHttpStatus() { return httpStatus; }
        public String getCode() { return code; }
    }
}
