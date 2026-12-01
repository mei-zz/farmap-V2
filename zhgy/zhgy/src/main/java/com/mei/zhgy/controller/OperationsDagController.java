package com.mei.zhgy.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mei.zhgy.context.BaseContext;
import com.mei.zhgy.result.Result;
import com.mei.zhgy.service.operations.AgronomyDagGateService;
import lombok.Data;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * REST endpoints for agronomy DAG plan drafts, atomic approval, plan listing,
 * and on-demand gate re-evaluation.
 */
@RestController
public class OperationsDagController {
    private final AgronomyDagGateService dagGateService;
    private final ObjectMapper objectMapper;

    @Autowired
    public OperationsDagController(AgronomyDagGateService dagGateService, ObjectMapper objectMapper) {
        this.dagGateService = dagGateService;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
    }

    @PostMapping("/api/copilot/plan-drafts")
    public Result<Map<String, Object>> createPlanDraft(@RequestBody(required = false) CreatePlanDraftRequest request) {
        Long actorId = requireActor();
        if (request == null) {
            throw new AgronomyDagGateService.DagException(400, "DAG_VALIDATION_FAILED", "请求体不能为空");
        }
        List<AgronomyDagGateService.DagNodeSpec> nodes = parseNodes(request.getNodes());
        var command = new AgronomyDagGateService.PlanDraftCommand(
                request.getFarmId(),
                request.getFieldId(),
                request.getCropCode(),
                request.getTitle(),
                request.getScenarioCode(),
                request.getAgentRunId(),
                nodes
        );
        return Result.success(dagGateService.createPlanDraft(command, actorId));
    }

    @PostMapping("/api/operations/plans/{planId}/approve")
    public Result<Map<String, Object>> approvePlan(@PathVariable String planId,
                                                   @RequestBody(required = false) ApprovePlanRequest request) {
        Long actorId = requireActor();
        List<AgronomyDagGateService.NodeOverride> overrides = null;
        if (request != null && request.getNodes() != null) {
            overrides = request.getNodes().stream()
                    .filter(item -> item != null)
                    .map(item -> new AgronomyDagGateService.NodeOverride(
                            item.getNodeKey(),
                            item.getTitle(),
                            item.getDetail(),
                            item.getPriority(),
                            item.getScheduledFor()
                    ))
                    .toList();
        }
        return Result.success(dagGateService.approvePlan(planId, overrides, actorId));
    }

    @GetMapping("/api/operations/plans")
    public Result<Map<String, Object>> listPlans() {
        Long actorId = requireActor();
        List<Map<String, Object>> items = dagGateService.listPlans(actorId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("count", items.size());
        return Result.success(body);
    }

    @PostMapping("/api/operations/plans/{planId}/reevaluate-gates")
    public Result<Map<String, Object>> reevaluateGates(@PathVariable String planId) {
        Long actorId = requireActor();
        return Result.success(dagGateService.reevaluatePlanGates(planId, actorId));
    }

    @PostMapping("/api/operations/plans/{planId}/suggest-weather-reschedule")
    public Result<Map<String, Object>> suggestWeatherReschedule(
            @PathVariable String planId,
            @RequestBody(required = false) WeatherRescheduleSuggestRequest request) {
        Long actorId = requireActor();
        var command = request == null ? null
                : new AgronomyDagGateService.WeatherRescheduleSuggestCommand(
                        request.getForceRainDate(),
                        request.getShiftDays());
        return Result.success(dagGateService.suggestWeatherReschedule(planId, command, actorId));
    }

    @PostMapping("/api/operations/plans/{planId}/apply-reschedule")
    public Result<Map<String, Object>> applyWeatherReschedule(
            @PathVariable String planId,
            @RequestBody(required = false) ApplyWeatherRescheduleRequest request) {
        Long actorId = requireActor();
        List<AgronomyDagGateService.RescheduleUpdateItem> updates = null;
        if (request != null && request.getUpdates() != null) {
            updates = request.getUpdates().stream()
                    .filter(item -> item != null)
                    .map(item -> new AgronomyDagGateService.RescheduleUpdateItem(
                            item.getTaskId(),
                            item.getScheduledFor(),
                            item.getReason()))
                    .toList();
        }
        return Result.success(dagGateService.applyWeatherReschedule(planId, updates, actorId));
    }

    @ExceptionHandler(AgronomyDagGateService.DagException.class)
    public ResponseEntity<Map<String, Object>> handleDagException(AgronomyDagGateService.DagException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", ex.getCode());
        body.put("message", ex.getMessage());
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.status(ex.getHttpStatus()).body(body);
    }

    private Long requireActor() {
        Long userId = BaseContext.getCurrentId();
        if (userId == null) {
            throw new AgronomyDagGateService.DagException(403, "FORBIDDEN", "用户未登录");
        }
        return userId;
    }

    private List<AgronomyDagGateService.DagNodeSpec> parseNodes(List<NodeDraftRequest> rawNodes) {
        if (rawNodes == null) return List.of();
        List<AgronomyDagGateService.DagNodeSpec> result = new ArrayList<>();
        for (NodeDraftRequest item : rawNodes) {
            if (item == null) {
                result.add(null);
                continue;
            }
            List<AgronomyDagGateService.DagDependencySpec> deps = new ArrayList<>();
            if (item.getDependsOn() != null) {
                for (DependencyRequest dep : item.getDependsOn()) {
                    if (dep == null) continue;
                    deps.add(new AgronomyDagGateService.DagDependencySpec(
                            dep.getFrom(),
                            dep.getEdgeType(),
                            dep.getMinDelayDays(),
                            dep.getMaxDelayDays(),
                            dep.getConditionExpr()
                    ));
                }
            }
            List<AgronomyDagGateService.DagGateSpec> gates = parseGates(item.getGates());
            result.add(new AgronomyDagGateService.DagNodeSpec(
                    item.getNodeKey(),
                    item.getTitle(),
                    item.getDetail(),
                    item.getTaskType(),
                    item.getPriority(),
                    item.getScheduledFor(),
                    item.getFieldId(),
                    deps,
                    gates
            ));
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private List<AgronomyDagGateService.DagGateSpec> parseGates(List<JsonNode> rawGates) {
        if (rawGates == null || rawGates.isEmpty()) return List.of();
        List<AgronomyDagGateService.DagGateSpec> gates = new ArrayList<>();
        for (JsonNode g : rawGates) {
            if (g == null || g.isNull()) continue;
            if (g.isTextual()) {
                gates.add(new AgronomyDagGateService.DagGateSpec(g.asText(), Map.of()));
            } else if (g.isObject()) {
                String gateType = g.hasNonNull("gateType") ? g.get("gateType").asText()
                        : g.hasNonNull("type") ? g.get("type").asText() : null;
                Map<String, Object> config = Map.of();
                JsonNode cfgNode = g.has("config") ? g.get("config") : g.get("gateConfig");
                if (cfgNode != null && cfgNode.isObject()) {
                    config = objectMapper.convertValue(cfgNode, Map.class);
                }
                if (gateType != null && !gateType.isBlank()) {
                    gates.add(new AgronomyDagGateService.DagGateSpec(gateType, config));
                }
            }
        }
        return gates;
    }

    @Data
    public static class CreatePlanDraftRequest {
        private Integer farmId;
        private String fieldId;
        private String cropCode;
        private String title;
        private String scenarioCode;
        private String agentRunId;
        private List<NodeDraftRequest> nodes;
    }

    @Data
    public static class NodeDraftRequest {
        private String nodeKey;
        private String title;
        private String detail;
        private String taskType;
        private String priority;
        private String scheduledFor;
        private String fieldId;
        private List<DependencyRequest> dependsOn;
        private List<JsonNode> gates;
    }

    @Data
    public static class DependencyRequest {
        private String from;
        private String edgeType;
        private Integer minDelayDays;
        private Integer maxDelayDays;
        private String conditionExpr;
    }

    @Data
    public static class ApprovePlanRequest {
        private List<NodeOverrideRequest> nodes;
    }

    @Data
    public static class NodeOverrideRequest {
        private String nodeKey;
        private String title;
        private String detail;
        private String priority;
        private String scheduledFor;
    }

    @Data
    public static class WeatherRescheduleSuggestRequest {
        private String forceRainDate;
        private Integer shiftDays;
    }

    @Data
    public static class ApplyWeatherRescheduleRequest {
        private List<RescheduleUpdateRequest> updates;
    }

    @Data
    public static class RescheduleUpdateRequest {
        private String taskId;
        private String scheduledFor;
        private String reason;
    }
}
