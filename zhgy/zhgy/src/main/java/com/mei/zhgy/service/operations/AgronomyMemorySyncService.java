package com.mei.zhgy.service.operations;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mei.zhgy.service.copilot.CopilotLongTermMemory;
import com.mei.zhgy.service.copilot.CopilotLongTermMemoryService;
import com.mei.zhgy.service.copilot.CopilotMemoryCandidate;
import com.mei.zhgy.service.copilot.CopilotMemoryProposalService;
import com.mei.zhgy.service.copilot.CopilotMemoryScope;
import com.mei.zhgy.service.copilot.CopilotMemoryType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Listens for {@link OperationsTaskCompletedEvent} and automatically writes verified
 * spray task completions into {@code copilot_long_term_memories} as authoritative FACT
 * records ({@code LAST_SPRAY_EVENT}, 60-day TTL, auto-superseding prior field spray memory).
 */
@Service
public class AgronomyMemorySyncService {
    private static final Logger log = LoggerFactory.getLogger(AgronomyMemorySyncService.class);
    private static final ZoneId AGRONOMY_ZONE = ZoneId.of("Asia/Shanghai");
    private static final long LAST_SPRAY_TTL_DAYS = 60L;

    private static final List<String> KNOWN_SPRAY_AGENTS = List.of(
            "石硫合剂", "波尔多液", "多菌灵", "代森锰锌", "甲基硫菌灵", "嘧菌酯", "吡唑醚菌酯",
            "苯醚甲环唑", "戊唑醇", "咪鲜胺", "春雷霉素", "中生菌素", "噻唑锌", "氢氧化铜",
            "阿维菌素", "吡虫啉", "啶虫脒", "高效氯氟氰菊酯", "甲维盐", "氯虫苯甲酰胺",
            "螺螨酯", "乙螨唑", "哒螨灵", "矿物油", "机油乳剂",
            "生物杀菌剂", "常规杀菌剂", "杀菌剂", "杀虫剂", "杀螨剂", "清园剂"
    );

    private static final List<String> SPRAY_ACTION_KEYWORDS = List.of(
            "石硫合剂", "波尔多液", "杀菌剂", "杀虫剂", "多菌灵", "代森锰锌",
            "喷施", "施药", "喷药", "打药", "清园喷", "叶面喷"
    );

    private final DataSource dataSource;
    private final CopilotLongTermMemoryService memoryService;
    private final ObjectMapper objectMapper;

    @Autowired
    public AgronomyMemorySyncService(@Autowired(required = false) DataSource dataSource,
                                     @Autowired(required = false) CopilotLongTermMemoryService memoryService,
                                     ObjectMapper objectMapper) {
        this.dataSource = dataSource;
        this.memoryService = memoryService;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
    }

    @EventListener
    public void handleTaskCompleted(OperationsTaskCompletedEvent event) {
        if (event == null || trimToNull(event.taskId()) == null) {
            return;
        }
        syncCompletedSprayTask(event.taskId(), event.completedAt(), event.actorId());
    }

    /**
     * Evaluates a completed task and, when it is a spray operation, directly persists
     * an authoritative {@code LAST_SPRAY_EVENT} memory without requiring a manual proposal.
     */
    public CopilotLongTermMemory syncCompletedSprayTask(String taskId, Instant completedAt, Long actorId) {
        if (dataSource == null || memoryService == null || trimToNull(taskId) == null) {
            return null;
        }
        Instant effectiveCompletedAt = completedAt == null ? Instant.now() : completedAt;
        try (Connection conn = dataSource.getConnection()) {
            CompletedTaskSnapshot snapshot = loadCompletedTask(conn, taskId);
            if (snapshot == null) {
                return null;
            }
            String taskType = resolveTaskType(conn, snapshot);
            boolean isSpray = "SPRAY".equalsIgnoreCase(taskType) || containsSprayKeyword(snapshot.combinedText());
            if (!isSpray) {
                return null;
            }

            Long ownerUserId = snapshot.ownerUserId() != null ? snapshot.ownerUserId() : actorId;
            if (ownerUserId == null) {
                log.warn("Skip spray memory sync for taskId={}: missing ownerUserId/actorId", taskId);
                return null;
            }

            String fieldId = trimToNull(snapshot.fieldId());
            if (fieldId == null && trimToNull(snapshot.planId()) != null) {
                fieldId = lookupPlanFieldId(conn, snapshot.planId());
            }

            CopilotMemoryScope scope;
            String scopeId;
            if (fieldId != null) {
                scope = CopilotMemoryScope.FIELD;
                scopeId = fieldId;
            } else {
                Integer farmId = trimToNull(snapshot.planId()) == null ? null : lookupPlanFarmId(conn, snapshot.planId());
                if (farmId != null) {
                    scope = CopilotMemoryScope.FARM;
                    scopeId = String.valueOf(farmId);
                } else {
                    scope = CopilotMemoryScope.USER;
                    scopeId = null;
                }
            }

            LocalDate completedDate = effectiveCompletedAt.atZone(AGRONOMY_ZONE).toLocalDate();
            String agent = extractSprayAgent(snapshot.combinedText());
            String valueDetail = agent != null ? agent : truncate(snapshot.title(), 80);
            String memoryValue = completedDate + " " + valueDetail;
            String displayText = "【工单台账核实】上次施药记录 = " + memoryValue
                    + "（来源工单：" + truncate(snapshot.title(), 60) + "，taskId=" + taskId + "）";

            Map<String, Object> structured = new LinkedHashMap<>();
            structured.put("source", "OPERATIONS_LEDGER");
            structured.put("factLevel", "FACT");
            structured.put("verified", true);
            structured.put("taskId", taskId);
            if (snapshot.planId() != null) structured.put("planId", snapshot.planId());
            if (fieldId != null) structured.put("fieldId", fieldId);
            structured.put("taskType", taskType == null ? "SPRAY" : taskType);
            structured.put("date", completedDate.toString());
            structured.put("agent", agent == null ? valueDetail : agent);
            structured.put("title", snapshot.title());
            if (snapshot.outcomeSummary() != null) structured.put("outcomeSummary", truncate(snapshot.outcomeSummary(), 180));

            String evidence = snapshot.title()
                    + (snapshot.outcomeSummary() != null ? "；完工摘要：" + snapshot.outcomeSummary() : "");
            Instant expiresAt = effectiveCompletedAt.plus(LAST_SPRAY_TTL_DAYS, ChronoUnit.DAYS);

            CopilotMemoryCandidate candidate = CopilotMemoryCandidate.builder()
                    .scope(scope)
                    .scopeId(scopeId)
                    .type(CopilotMemoryType.ORCHARD_PROFILE)
                    .key(CopilotMemoryProposalService.OrchardProfileKey.LAST_SPRAY_EVENT.memoryKey())
                    .value(truncate(memoryValue, CopilotMemoryProposalService.MAX_PROFILE_VALUE_LENGTH))
                    .displayText(displayText)
                    .structuredJson(toJson(structured))
                    .evidenceQuote(truncate(evidence, 256))
                    .confidence(new BigDecimal("1.000"))
                    .expiresAt(expiresAt)
                    .build();

            String sourceConv = snapshot.planId() != null
                    ? truncate("operations:" + snapshot.planId(), 96)
                    : "operations:ledger";
            String sourceTurn = truncate(taskId, 96);

            CopilotLongTermMemory saved = memoryService.writeAuthoritativeFact(ownerUserId, candidate, sourceConv, sourceTurn);
            log.info("Synced completed spray taskId={} to authoritative FACT memoryId={} scope={}({}) value={}",
                    taskId, saved.getMemoryId(), scope, scopeId, memoryValue);
            return saved;
        } catch (Exception ex) {
            log.warn("Failed to sync completed spray taskId={} to long-term memory: {}", taskId, ex.getMessage());
            return null;
        }
    }

    private CompletedTaskSnapshot loadCompletedTask(Connection conn, String taskId) throws SQLException {
        String sql = "SELECT t.task_id, t.title, t.goal, t.field_id, t.owner_user_id, t.plan_id, t.plan_node_key, "
                + "o.summary AS outcome_summary, o.notes AS outcome_notes "
                + "FROM agent_operations_tasks t "
                + "LEFT JOIN agent_operation_outcomes o ON o.task_id = t.task_id "
                + "WHERE t.task_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                Long ownerId = rs.getObject("owner_user_id") == null ? null : rs.getLong("owner_user_id");
                return new CompletedTaskSnapshot(
                        rs.getString("task_id"),
                        rs.getString("title"),
                        rs.getString("goal"),
                        rs.getString("field_id"),
                        ownerId,
                        rs.getString("plan_id"),
                        rs.getString("plan_node_key"),
                        rs.getString("outcome_summary"),
                        rs.getString("outcome_notes")
                );
            }
        }
    }

    private String resolveTaskType(Connection conn, CompletedTaskSnapshot snapshot) {
        // 1. Check TASK_CREATED event metadata_json written by AgronomyDagGateService
        String eventSql = "SELECT metadata_json FROM operations_task_events "
                + "WHERE task_id = ? AND event_type = 'TASK_CREATED' ORDER BY created_at ASC LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(eventSql)) {
            ps.setString(1, snapshot.taskId());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String meta = rs.getString("metadata_json");
                    if (trimToNull(meta) != null) {
                        JsonNode node = objectMapper.readTree(meta);
                        if (node.hasNonNull("taskType")) {
                            String tt = trimToNull(node.get("taskType").asText());
                            if (tt != null) return tt.toUpperCase(Locale.ROOT);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // Fallback to plan DSL
        }

        // 2. Fallback to plan dag_dsl_json if task belongs to a DAG plan
        if (trimToNull(snapshot.planId()) != null && trimToNull(snapshot.planNodeKey()) != null) {
            String planSql = "SELECT dag_dsl_json FROM agent_operation_plans WHERE plan_id = ?";
            try (PreparedStatement ps = conn.prepareStatement(planSql)) {
                ps.setString(1, snapshot.planId());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String dsl = rs.getString("dag_dsl_json");
                        if (trimToNull(dsl) != null) {
                            JsonNode arr = objectMapper.readTree(dsl);
                            if (arr.isArray()) {
                                for (JsonNode item : arr) {
                                    if (snapshot.planNodeKey().equals(item.path("nodeKey").asText(null))) {
                                        String tt = trimToNull(item.path("taskType").asText(null));
                                        if (tt != null) return tt.toUpperCase(Locale.ROOT);
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // Fallback to keyword detection
            }
        }
        return null;
    }

    private String lookupPlanFieldId(Connection conn, String planId) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT field_id FROM agent_operation_plans WHERE plan_id = ?")) {
            ps.setString(1, planId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return trimToNull(rs.getString("field_id"));
            }
        } catch (SQLException ignored) {
        }
        return null;
    }

    private Integer lookupPlanFarmId(Connection conn, String planId) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT farm_id FROM agent_operation_plans WHERE plan_id = ?")) {
            ps.setString(1, planId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getObject("farm_id") != null) {
                    return rs.getInt("farm_id");
                }
            }
        } catch (SQLException ignored) {
        }
        return null;
    }

    static boolean containsSprayKeyword(String text) {
        if (text == null || text.isBlank()) return false;
        for (String kw : SPRAY_ACTION_KEYWORDS) {
            if (text.contains(kw)) return true;
        }
        for (String agent : KNOWN_SPRAY_AGENTS) {
            if (text.contains(agent)) return true;
        }
        return false;
    }

    static String extractSprayAgent(String text) {
        if (text == null || text.isBlank()) return null;
        for (String agent : KNOWN_SPRAY_AGENTS) {
            if (text.contains(agent)) {
                return agent;
            }
        }
        return null;
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) return "";
        String t = value.trim();
        return t.length() <= maxLen ? t : t.substring(0, maxLen);
    }

    private record CompletedTaskSnapshot(
            String taskId,
            String title,
            String goal,
            String fieldId,
            Long ownerUserId,
            String planId,
            String planNodeKey,
            String outcomeSummary,
            String outcomeNotes
    ) {
        String combinedText() {
            StringBuilder sb = new StringBuilder();
            if (title != null) sb.append(title).append(' ');
            if (goal != null) sb.append(goal).append(' ');
            if (outcomeSummary != null) sb.append(outcomeSummary).append(' ');
            if (outcomeNotes != null) sb.append(outcomeNotes);
            return sb.toString();
        }
    }
}
