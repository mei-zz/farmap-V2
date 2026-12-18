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
        int resolvedFarmId = farmId == null || farmId <= 0 ? 7 : farmId;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("farmId", resolvedFarmId);
        out.put("signalRules", loadSignalRules(resolvedFarmId));
        out.put("diagnoses", loadRecentDiagnoses(resolvedFarmId));
        Map<String, Object> taskBundle = loadTasksAndStats(resolvedFarmId, actor);
        out.put("tasks", taskBundle.get("tasks"));
        out.put("taskStats", taskBundle.get("stats"));
        out.put("accumulatedYoY", loadCrispPlumAccumulatedYoY(resolvedFarmId));
        return Result.success(out);
    }

    /** Only active rules matching the current farm's registered crops are returned. */
    private List<Map<String, Object>> loadSignalRules(int farmId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        List<String> crops = loadFarmCropCodes(farmId);
        if (crops.isEmpty()) return rows;
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < crops.size(); i++) {
            if (i > 0) placeholders.append(',');
            placeholders.append('?');
        }
        String sql = "SELECT rule_id, crop_code, stage_code, signal_type, signal_key, operator, threshold_value, unit, judgement, recommendation, priority "
                + "FROM agri_signal_rule WHERE status = 'ACTIVE' AND LOWER(TRIM(crop_code)) IN (" + placeholders + ") "
                + "ORDER BY priority DESC, rule_id ASC LIMIT 12";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < crops.size(); i++) ps.setString(i + 1, crops.get(i));
            try (ResultSet rs = ps.executeQuery()) {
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
            }
        } catch (Exception ex) {
            log.warn("loadSignalRules failed: {}", ex.getMessage());
        }
        return rows;
    }

    private List<String> loadFarmCropCodes(int farmId) {
        List<String> crops = new ArrayList<>();
        String sql = "SELECT DISTINCT LOWER(TRIM(crop)) AS crop FROM farm_fields WHERE farm_id=? AND status='ACTIVE' AND crop IS NOT NULL AND TRIM(crop) <> ''";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, farmId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String crop = rs.getString("crop");
                    if (crop != null && !crop.isBlank() && !crops.contains(crop)) crops.add(crop);
                }
            }
        } catch (Exception ex) {
            log.warn("loadFarmCropCodes failed: {}", ex.getMessage());
        }
        if (crops.isEmpty()) {
            try (Connection c = dataSource.getConnection();
                 PreparedStatement ps = c.prepareStatement("SELECT LOWER(TRIM(type)) FROM farm WHERE id=?")) {
                ps.setInt(1, farmId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String crop = rs.getString(1);
                        if (crop != null && !crop.isBlank()) crops.add(crop);
                    }
                }
            } catch (Exception ex) {
                log.warn("loadFarmTypeCrop failed: {}", ex.getMessage());
            }
        }
        if (crops.isEmpty()) crops.add("plum");
        return crops;
    }

    /**
     * Diagnoses are strictly scoped to the selected farm and to active fields
     * registered on that farm; legacy/demo rows from other crops or farms are
     * never mixed into the current farm inbox.
     */
    private List<Map<String, Object>> loadRecentDiagnoses(int farmId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        String sql = "SELECT d.diagnosis_id, d.farm_id, d.field_id, d.crop, d.status, d.risk_level, d.confidence, d.summary, d.mode, d.payload_json, d.created_at "
                + "FROM agent_diagnoses d "
                + "JOIN farm_fields f ON f.field_id = d.field_id AND f.farm_id = d.farm_id AND f.status='ACTIVE' "
                + "WHERE d.farm_id = ? AND (d.crop IS NULL OR TRIM(d.crop) = '' OR f.crop IS NULL OR TRIM(f.crop) = '' OR LOWER(TRIM(d.crop)) = LOWER(TRIM(f.crop))) "
                + "ORDER BY d.created_at DESC LIMIT 24";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, farmId);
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
                    JsonNode payload = parsePayload(rs.getString("payload_json"));
                    d.put("title", extractDiagnosisTitle(payload));
                    List<String> images = extractImageUrls(payload);
                    d.put("imageUrl", images.isEmpty() ? null : images.get(0));
                    d.put("imageUrls", images);
                    rows.add(d);
                }
            }
        } catch (Exception ex) {
            log.warn("loadRecentDiagnoses failed: {}", ex.getMessage());
        }
        return rows;
    }

    private JsonNode parsePayload(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) return null;
        try { return mapper.readTree(payloadJson); } catch (Exception ignored) { return null; }
    }

    private String extractDiagnosisTitle(JsonNode root) {
        if (root == null) return null;
        String title = root.path("diagnosis").path("title").asText("");
        if (title.isBlank()) title = root.path("title").asText("");
        return title.isBlank() ? null : title.trim();
    }

    private boolean isImageUrl(String value) {
        return value != null && (value.startsWith("http://") || value.startsWith("https://") || value.startsWith("/uploads/"));
    }

    private List<String> extractImageUrls(JsonNode root) {
        List<String> images = new ArrayList<>();
        if (root == null) return images;
        // Prefer original field/camera evidence, then similarity assets and direct input fields.
        JsonNode evidence = root.path("evidence");
        if (evidence.isArray()) {
            for (JsonNode item : evidence) {
                String modality = item.path("modality").asText("");
                if (!"camera".equalsIgnoreCase(modality) && !"image".equalsIgnoreCase(modality)) continue;
                addImageCandidate(images, item.path("preview").path("imageUrl").asText(""));
                addImageCandidate(images, item.path("preview").path("url").asText(""));
                addImageCandidate(images, item.path("imageUrl").asText(""));
            }
            for (JsonNode item : evidence) {
                addImageCandidate(images, item.path("preview").path("imageUrl").asText(""));
                addImageCandidate(images, item.path("preview").path("url").asText(""));
                addImageCandidate(images, item.path("imageUrl").asText(""));
            }
        }
        addImageCandidate(images, root.path("imageUrl").asText(""));
        addImageCandidate(images, root.path("image_url").asText(""));
        addImageCandidate(images, root.path("input").path("imageUrl").asText(""));
        JsonNode inputImages = root.path("input").path("imageUrls");
        if (inputImages.isArray()) {
            for (JsonNode value : inputImages) addImageCandidate(images, value.asText(""));
        }
        if (images.size() > 5) images = new ArrayList<>(images.subList(0, 5));
        return images;
    }

    private void addImageCandidate(List<String> images, String url) {
        if (isImageUrl(url)) {
            String trimmed = url.trim();
            if (!images.contains(trimmed)) images.add(trimmed);
        }
    }

    /**
     * Mirrors the canonical Operations task-view scope: only tasks belonging to
     * active fields of the selected farm and visible to the acting user.
     */
    private Map<String, Object> loadTasksAndStats(int farmId, Long actorId) {
        List<Map<String, Object>> tasks = new ArrayList<>();
        int open = 0, inProgress = 0, blocked = 0, completed = 0, cancelled = 0;
        String sql = "SELECT t.task_id, t.title, t.field_id, t.diagnosis_id, t.status, t.priority, t.goal, t.assignee, t.scheduled_for, t.created_at, t.updated_at "
                + "FROM agent_operations_tasks t "
                + "JOIN farm_fields f ON f.field_id = t.field_id AND f.farm_id = ? AND f.status='ACTIVE' "
                + "WHERE (t.owner_user_id IS NULL OR t.owner_user_id = ?) "
                + "ORDER BY t.created_at DESC LIMIT 200";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, farmId);
            ps.setLong(2, actorId == null ? 0L : actorId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String st = Optional.ofNullable(rs.getString("status")).orElse("OPEN").toUpperCase();
                    if ("COMPLETED".equals(st) || "DONE".equals(st)) completed++;
                    else if ("CANCELLED".equals(st)) cancelled++;
                    else if ("BLOCKED".equals(st)) blocked++;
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
            }
        } catch (Exception ex) {
            log.warn("loadTasksAndStats failed: {}", ex.getMessage());
        }
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("open", open);
        stats.put("inProgress", inProgress);
        stats.put("blocked", blocked);
        stats.put("completed", completed);
        stats.put("cancelled", cancelled);
        stats.put("total", open + inProgress + blocked + completed + cancelled);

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
