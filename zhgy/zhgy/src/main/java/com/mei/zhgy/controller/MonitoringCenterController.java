package com.mei.zhgy.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mei.zhgy.context.BaseContext;
import com.mei.zhgy.result.Result;
import com.mei.zhgy.service.knowledge.KnowledgeBackendException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;

/**
 * Aggregated read endpoint for the Agronomy Alert & Operations Execution Center (/monitoring).
 * Serves real signal rules, risk-ranked diagnoses, operations tasks, and crisp-plum YoY accumulated temperature.
 */
@RestController
@RequestMapping("/api/operations")
public class MonitoringCenterController {
    private static final Logger log = LoggerFactory.getLogger(MonitoringCenterController.class);
    private final DataSource dataSource;
    private final ObjectMapper mapper = new ObjectMapper();

    @Autowired
    public MonitoringCenterController(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @GetMapping("/monitoring-center")
    public Result<Map<String, Object>> centerOverview(@RequestParam(required = false, defaultValue = "7") Integer farmId) {
        Long actor = BaseContext.getCurrentId();
        if (actor == null) throw KnowledgeBackendException.forbidden(null);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("farmId", farmId);
        out.put("signalRules", loadSignalRules());
        out.put("diagnoses", loadRecentDiagnoses(farmId));
        Map<String, Object> taskBundle = loadTasksAndStats();
        out.put("tasks", taskBundle.get("tasks"));
        out.put("taskStats", taskBundle.get("stats"));
        out.put("accumulatedYoY", loadCrispPlumAccumulatedYoY(farmId));
        return Result.success(out);
    }

    private List<Map<String, Object>> loadSignalRules() {
        List<Map<String, Object>> rows = new ArrayList<>();
        String sql = "SELECT rule_id, crop_code, stage_code, signal_type, signal_key, operator, threshold_value, unit, judgement, recommendation, priority "
                + "FROM agri_signal_rule WHERE status = 'ACTIVE' ORDER BY priority DESC, rule_id ASC LIMIT 12";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("ruleId", rs.getString("rule_id"));
                r.put("cropCode", rs.getString("crop_code"));
                r.put("stageCode", rs.getString("stage_code"));
                r.put("signalType", rs.getString("signal_type"));
                r.put("signalKey", rs.getString("signal_key"));
                r.put("operator", rs.getString("operator"));
                r.put("thresholdValue", rs.getBigDecimal("threshold_value"));
                r.put("unit", rs.getString("unit"));
                r.put("judgement", rs.getString("judgement"));
                r.put("recommendation", rs.getString("recommendation"));
                r.put("priority", rs.getInt("priority"));
                rows.add(r);
            }
        } catch (Exception ex) {
            log.warn("loadSignalRules failed: {}", ex.getMessage());
        }
        return rows;
    }

    private List<Map<String, Object>> loadRecentDiagnoses(Integer farmId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        String sql = "SELECT diagnosis_id, farm_id, field_id, crop, status, risk_level, confidence, summary, mode, payload_json, created_at "
                + "FROM agent_diagnoses ORDER BY (CASE WHEN farm_id = ? THEN 0 ELSE 1 END), created_at DESC LIMIT 24";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, farmId == null ? 7 : farmId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("diagnosisId", rs.getString("diagnosis_id"));
                    d.put("farmId", rs.getObject("farm_id"));
                    d.put("fieldId", rs.getString("field_id"));
                    d.put("crop", rs.getString("crop"));
                    d.put("status", rs.getString("status"));
                    d.put("riskLevel", rs.getString("risk_level"));
                    d.put("confidence", rs.getObject("confidence"));
                    d.put("summary", rs.getString("summary"));
                    d.put("mode", rs.getString("mode"));
                    d.put("createdAt", rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toString());
                    d.put("imageUrl", extractImageUrl(rs.getString("payload_json")));
                    rows.add(d);
                }
            }
        } catch (Exception ex) {
            log.warn("loadRecentDiagnoses failed: {}", ex.getMessage());
        }
        return rows;
    }

    private String extractImageUrl(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) return null;
        try {
            JsonNode root = mapper.readTree(payloadJson);
            String[] candidates = {
                    root.path("imageUrl").asText(""),
                    root.path("image_url").asText(""),
                    root.path("input").path("imageUrl").asText(""),
                    root.path("evidence").path("imageUrl").asText("")
            };
            for (String u : candidates) {
                if (u != null && (u.startsWith("http://") || u.startsWith("https://") || u.startsWith("/uploads/"))) {
                    return u;
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    private Map<String, Object> loadTasksAndStats() {
        List<Map<String, Object>> tasks = new ArrayList<>();
        int open = 0, inProgress = 0, completed = 0, cancelled = 0;
        String sql = "SELECT task_id, title, field_id, diagnosis_id, status, priority, goal, assignee, scheduled_for, created_at, updated_at "
                + "FROM agent_operations_tasks ORDER BY created_at DESC LIMIT 40";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String st = Optional.ofNullable(rs.getString("status")).orElse("OPEN").toUpperCase();
                if ("COMPLETED".equals(st) || "DONE".equals(st)) completed++;
                else if ("CANCELLED".equals(st)) cancelled++;
                else if ("IN_PROGRESS".equals(st) || "STARTED".equals(st)) inProgress++;
                else open++;

                Map<String, Object> t = new LinkedHashMap<>();
                t.put("taskId", rs.getString("task_id"));
                t.put("title", rs.getString("title"));
                t.put("fieldId", rs.getString("field_id"));
                t.put("diagnosisId", rs.getString("diagnosis_id"));
                t.put("status", st);
                t.put("priority", rs.getString("priority"));
                t.put("goal", rs.getString("goal"));
                t.put("assignee", rs.getString("assignee"));
                t.put("scheduledFor", rs.getString("scheduled_for"));
                t.put("createdAt", rs.getString("created_at"));
                t.put("updatedAt", rs.getString("updated_at"));
                tasks.add(t);
            }
        } catch (Exception ex) {
            log.warn("loadTasksAndStats failed: {}", ex.getMessage());
        }
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("open", open);
        stats.put("inProgress", inProgress);
        stats.put("completed", completed);
        stats.put("cancelled", cancelled);
        stats.put("total", open + inProgress + completed + cancelled);

        Map<String, Object> bundle = new LinkedHashMap<>();
        bundle.put("tasks", tasks);
        bundle.put("stats", stats);
        return bundle;
    }

    private Map<String, Object> loadCrispPlumAccumulatedYoY(Integer farmId) {
        int currentYear = LocalDate.now().getYear();
        int lastYear = currentYear - 1;
        int targetFarm = (farmId != null && farmId > 0) ? farmId : 7;

        List<Map<String, Object>> thisYear = queryAccumulatedSeries(targetFarm, currentYear);
        List<Map<String, Object>> lastYearSeries = queryAccumulatedSeries(targetFarm, lastYear);
        int resolvedFarmId = targetFarm;
        if (thisYear.isEmpty() && lastYearSeries.isEmpty() && targetFarm != 1) {
            // Historical crisp-plum accumulated temperature records are stored under farm_id=1
            thisYear = queryAccumulatedSeries(1, currentYear);
            lastYearSeries = queryAccumulatedSeries(1, lastYear);
            resolvedFarmId = 1;
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("cropLabel", "脆李有效积温（≥10°C 基准）");
        res.put("currentYear", currentYear);
        res.put("lastYear", lastYear);
        res.put("sourceFarmId", resolvedFarmId);
        res.put("thisYear", downsample(thisYear, 24));
        res.put("lastYearSeries", downsample(lastYearSeries, 24));
        res.put("latestThisYear", thisYear.isEmpty() ? null : thisYear.get(thisYear.size() - 1).get("accTemp"));
        res.put("latestLastYear", lastYearSeries.isEmpty() ? null : lastYearSeries.get(lastYearSeries.size() - 1).get("accTemp"));
        return res;
    }

    private List<Map<String, Object>> queryAccumulatedSeries(int farmId, int year) {
        List<Map<String, Object>> items = new ArrayList<>();
        String sql = "SELECT date, temperature FROM accumulated_temperature WHERE farm_id = ? AND YEAR(date) = ? ORDER BY date ASC";
        BigDecimal threshold = new BigDecimal("10");
        BigDecimal acc = BigDecimal.ZERO;
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, farmId);
            ps.setInt(2, year);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    BigDecimal temp = rs.getBigDecimal("temperature");
                    if (temp == null) continue;
                    BigDecimal daily = temp.subtract(threshold);
                    if (daily.compareTo(BigDecimal.ZERO) > 0) acc = acc.add(daily);
                    Map<String, Object> pt = new LinkedHashMap<>();
                    pt.put("date", rs.getDate("date").toString());
                    pt.put("temperature", temp.doubleValue());
                    pt.put("accTemp", Math.round(acc.doubleValue() * 10.0) / 10.0);
                    items.add(pt);
                }
            }
        } catch (Exception ex) {
            log.warn("queryAccumulatedSeries failed: {}", ex.getMessage());
        }
        return items;
    }

    private List<Map<String, Object>> downsample(List<Map<String, Object>> list, int maxPoints) {
        if (list.size() <= maxPoints) return list;
        List<Map<String, Object>> sampled = new ArrayList<>(maxPoints);
        double step = (double) (list.size() - 1) / (maxPoints - 1);
        for (int i = 0; i < maxPoints; i++) {
            sampled.add(list.get((int) Math.round(i * step)));
        }
        return sampled;
    }
}
