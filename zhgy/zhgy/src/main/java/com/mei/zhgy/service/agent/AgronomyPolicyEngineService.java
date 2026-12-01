package com.mei.zhgy.service.agent;

import com.mei.zhgy.context.BaseContext;
import com.mei.zhgy.service.CurrentWeatherService;
import com.mei.zhgy.vo.CurrentWeatherResponse;
import com.mei.zhgy.vo.WeatherForecastDay;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import com.mei.zhgy.service.copilot.CopilotMemoryProposalService;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic agronomy policy evaluation engine.
 * Evaluates active rules from {@code agri_signal_rule} against live farm weather
 * and recent {@code agent_diagnoses} risk records to compute triggered alerts,
 * today's spray window, and a compact prompt summary for agent context injection.
 */
@Service
public class AgronomyPolicyEngineService {
    private static final Logger log = LoggerFactory.getLogger(AgronomyPolicyEngineService.class);
    private static final Pattern NUMBER_PATTERN = Pattern.compile("-?\\d+(?:\\.\\d+)?");

    private final DataSource dataSource;
    private CurrentWeatherService currentWeatherService;

    @Autowired
    public AgronomyPolicyEngineService(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public AgronomyPolicyEngineService(DataSource dataSource, CurrentWeatherService currentWeatherService) {
        this.dataSource = dataSource;
        this.currentWeatherService = currentWeatherService;
    }

    @Autowired(required = false)
    public void setCurrentWeatherService(CurrentWeatherService currentWeatherService) {
        this.currentWeatherService = currentWeatherService;
    }

    /**
     * Evaluates all active agronomy signal rules for the target farm using the current
     * request actor (if present) for live weather lookup.
     */
    public Map<String, Object> evaluateFarmPolicy(int farmId, String cropHint) {
        return evaluateFarmPolicy(farmId, cropHint, BaseContext.getCurrentId());
    }

    /**
     * Evaluates all active agronomy signal rules for the target farm with an explicit actor ID.
     */
    public Map<String, Object> evaluateFarmPolicy(int farmId, String cropHint, Long actorId) {
        return evaluateFarmPolicy(farmId, cropHint, actorId, null);
    }

    public Map<String, Object> evaluateFarmPolicy(int farmId, String cropHint, Long actorId,
                                                  Map<String, String> confirmedMemories) {
        String resolvedCrop = resolveCropCode(cropHint);
        List<SignalRule> activeRules = loadActiveRules();
        List<DiagnosisRecord> recentDiagnoses = loadRecentDiagnoses(farmId);
        CurrentWeatherResponse weather = fetchWeatherSafely(farmId, actorId);
        WeatherMetrics metrics = extractWeatherMetrics(weather);

        List<Map<String, Object>> triggeredRules = new ArrayList<>();
        int evaluatedCount = 0;

        for (SignalRule rule : activeRules) {
            if (!matchesCrop(rule.cropCode(), resolvedCrop)) {
                continue;
            }
            evaluatedCount++;

            RuleEvaluation eval = evaluateRule(rule, metrics, recentDiagnoses);
            if (eval.triggered()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("ruleId", rule.ruleId());
                item.put("cropCode", rule.cropCode());
                item.put("stageCode", rule.stageCode());
                item.put("signalType", rule.signalType());
                item.put("signalKey", rule.signalKey());
                item.put("operator", rule.operator());
                item.put("thresholdValue", rule.thresholdValue());
                item.put("unit", rule.unit());
                item.put("observedValue", eval.observedValue());
                item.put("judgement", rule.judgement());
                item.put("recommendation", rule.recommendation());
                item.put("sourceRef", rule.sourceRef());
                item.put("priority", rule.priority());
                item.put("triggerReason", eval.reason());
                triggeredRules.add(item);
            }
        }

        SprayWindowAssessment sprayWindow = assessSprayWindow(metrics);
        List<String> memoryAlerts = evaluateMemoryAlerts(confirmedMemories);
        String promptSummary = buildPromptSummary(
                farmId, cropHint, resolvedCrop, activeRules.size(),
                triggeredRules, sprayWindow, metrics, recentDiagnoses, memoryAlerts);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("farmId", farmId);
        result.put("cropHint", cropHint);
        result.put("resolvedCropCode", resolvedCrop);
        result.put("allActiveRulesCount", activeRules.size());
        result.put("evaluatedRulesCount", evaluatedCount);
        result.put("triggeredRules", triggeredRules);
        result.put("todaySprayWindow", sprayWindow.level());
        result.put("sprayWindowReason", sprayWindow.reason());
        result.put("weatherSnapshot", metrics.toMap());
        result.put("recentDiagnosisCount", recentDiagnoses.size());
        if (!memoryAlerts.isEmpty()) {
            result.put("memoryAlerts", memoryAlerts);
        }
        result.put("promptSummary", promptSummary);
        return result;
    }

    private List<SignalRule> loadActiveRules() {
        List<SignalRule> rules = new ArrayList<>();
        if (dataSource == null) {
            return rules;
        }
        String sql = "SELECT rule_id, crop_code, stage_code, signal_type, signal_key, operator, "
                + "threshold_value, unit, judgement, recommendation, source_ref, priority "
                + "FROM agri_signal_rule WHERE status = 'ACTIVE' ORDER BY priority DESC, rule_id ASC";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rules.add(new SignalRule(
                        rs.getString("rule_id"),
                        rs.getString("crop_code"),
                        rs.getString("stage_code"),
                        rs.getString("signal_type"),
                        rs.getString("signal_key"),
                        rs.getString("operator"),
                        rs.getBigDecimal("threshold_value"),
                        rs.getString("unit"),
                        rs.getString("judgement"),
                        rs.getString("recommendation"),
                        rs.getString("source_ref"),
                        rs.getInt("priority")
                ));
            }
        } catch (Exception ex) {
            log.warn("Failed to load active rules from agri_signal_rule: {}", ex.getMessage());
        }
        return rules;
    }

    private List<DiagnosisRecord> loadRecentDiagnoses(int farmId) {
        List<DiagnosisRecord> records = new ArrayList<>();
        if (dataSource == null) {
            return records;
        }
        String sql = "SELECT diagnosis_id, farm_id, field_id, crop, status, risk_level, confidence, summary, mode, created_at "
                + "FROM agent_diagnoses WHERE farm_id = ? ORDER BY created_at DESC LIMIT 20";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, farmId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Timestamp createdAt = rs.getTimestamp("created_at");
                    Double confidence = rs.getObject("confidence") instanceof Number n ? n.doubleValue() : null;
                    records.add(new DiagnosisRecord(
                            rs.getString("diagnosis_id"),
                            rs.getString("field_id"),
                            rs.getString("crop"),
                            rs.getString("status"),
                            rs.getString("risk_level"),
                            confidence,
                            rs.getString("summary"),
                            rs.getString("mode"),
                            createdAt == null ? null : createdAt.toString()
                    ));
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to load recent diagnoses for farmId={}: {}", farmId, ex.getMessage());
        }
        return records;
    }

    private CurrentWeatherResponse fetchWeatherSafely(int farmId, Long actorId) {
        if (currentWeatherService == null) {
            return null;
        }
        Long resolvedActor = actorId != null ? actorId : lookupFarmOwnerId(farmId);
        if (resolvedActor == null) {
            return null;
        }
        try {
            return currentWeatherService.get(farmId, resolvedActor, true);
        } catch (Exception ex) {
            log.warn("Live weather lookup failed for farmId={}: {}", farmId, ex.getMessage());
            return null;
        }
    }

    private Long lookupFarmOwnerId(int farmId) {
        if (dataSource == null) {
            return null;
        }
        String sql = "SELECT user_id FROM farm WHERE id = ? LIMIT 1";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, farmId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    Object val = rs.getObject("user_id");
                    if (val instanceof Number n) {
                        return n.longValue();
                    }
                }
            }
        } catch (Exception ignored) {
            // Optional fallback when BaseContext has no current user
        }
        return null;
    }

    private WeatherMetrics extractWeatherMetrics(CurrentWeatherResponse weather) {
        if (weather == null || !"READY".equalsIgnoreCase(weather.status())) {
            return new WeatherMetrics(false, null, null, null, null, null, null, null, null, null, null, null);
        }
        Double currentTemp = parseFirstDouble(weather.temperature());
        Double humidity = parseFirstDouble(weather.humidity());
        Double windLevel = parseMaxDouble(weather.windPower());
        Double rainfall14d = weather.rainfall14d();
        Double rainfall24h = weather.rainfallForecast24h();
        Integer rainProb24h = weather.rainfallProbability24h();

        Double todayMaxTemp = currentTemp;
        Double todayMinTemp = currentTemp;
        int forecastConsecutiveRain = 0;

        List<WeatherForecastDay> forecast = weather.forecast();
        if (forecast != null && !forecast.isEmpty()) {
            WeatherForecastDay first = forecast.get(0);
            Double fMax = parseFirstDouble(first.temperatureMax());
            Double fMin = parseFirstDouble(first.temperatureMin());
            if (fMax != null && (todayMaxTemp == null || fMax > todayMaxTemp)) {
                todayMaxTemp = fMax;
            }
            if (fMin != null && (todayMinTemp == null || fMin < todayMinTemp)) {
                todayMinTemp = fMin;
            }

            int streak = 0;
            for (WeatherForecastDay day : forecast) {
                if (isRainyDay(day)) {
                    streak++;
                    if (streak > forecastConsecutiveRain) {
                        forecastConsecutiveRain = streak;
                    }
                } else {
                    streak = 0;
                }
            }
        }

        int consecutiveRainDays = forecastConsecutiveRain;
        if (weather.rainfallForecastDays() != null && weather.rainfallForecastDays() > consecutiveRainDays) {
            consecutiveRainDays = weather.rainfallForecastDays();
        }
        if (consecutiveRainDays == 0 && isRainyCondition(weather.condition())) {
            consecutiveRainDays = 1;
        }

        return new WeatherMetrics(
                true,
                currentTemp,
                todayMaxTemp,
                todayMinTemp,
                humidity,
                windLevel,
                weather.windPower(),
                weather.condition(),
                rainfall14d,
                rainfall24h,
                rainProb24h,
                consecutiveRainDays
        );
    }

    private RuleEvaluation evaluateRule(SignalRule rule, WeatherMetrics metrics, List<DiagnosisRecord> diagnoses) {
        String signalType = safeUpper(rule.signalType());
        String signalKey = rule.signalKey() == null ? "" : rule.signalKey().trim();

        boolean isNumericRule = "THRESHOLD".equals(signalType)
                || (rule.operator() != null && !rule.operator().isBlank() && rule.thresholdValue() != null);

        if (isNumericRule && rule.thresholdValue() != null) {
            return evaluateThresholdRule(rule, signalKey, metrics);
        }
        return evaluateVisualOrSymptomRule(rule, signalKey, diagnoses);
    }

    private RuleEvaluation evaluateThresholdRule(SignalRule rule, String signalKey, WeatherMetrics metrics) {
        if (!metrics.ready()) {
            return RuleEvaluation.notTriggered();
        }
        String keyLower = signalKey.toLowerCase(Locale.ROOT);
        String unitLower = rule.unit() == null ? "" : rule.unit().toLowerCase(Locale.ROOT);
        Double observed = null;
        String metricLabel = signalKey;

        if (containsAny(keyLower, "高温", "热害", "日最高温", "最高温", "heat", "high_temp")) {
            observed = metrics.maxTempC() != null ? metrics.maxTempC() : metrics.currentTempC();
            metricLabel = "最高气温";
        } else if (containsAny(keyLower, "低温", "冻害", "霜冻", "寒潮", "cold", "freeze", "low_temp")) {
            observed = metrics.minTempC() != null ? metrics.minTempC() : metrics.currentTempC();
            metricLabel = "最低气温";
        } else if (containsAny(keyLower, "连续降雨", "连阴雨", "降雨天数", "阴雨", "rain_day", "consecutive_rain")) {
            observed = metrics.consecutiveRainDays() == null ? null : metrics.consecutiveRainDays().doubleValue();
            metricLabel = "连续降雨天数";
        } else if (containsAny(keyLower, "14天降雨", "累计降雨", "总降雨", "rainfall14d")) {
            observed = metrics.rainfall14d();
            metricLabel = "近14天累计降雨";
        } else if (containsAny(keyLower, "降雨", "降水", "暴雨", "rain", "precip")) {
            if (containsAny(unitLower, "天", "day")) {
                observed = metrics.consecutiveRainDays() == null ? null : metrics.consecutiveRainDays().doubleValue();
                metricLabel = "连续降雨天数";
            } else {
                observed = metrics.rainfall24h() != null ? metrics.rainfall24h() : metrics.rainfall14d();
                metricLabel = metrics.rainfall24h() != null ? "未来24h降雨量" : "近14天降雨量";
            }
        } else if (containsAny(keyLower, "风力", "大风", "风速", "wind")) {
            observed = metrics.windLevel();
            metricLabel = "风力等级";
        } else if (containsAny(keyLower, "湿度", "humidity")) {
            observed = metrics.humidityPct();
            metricLabel = "空气湿度";
        } else if (containsAny(keyLower, "气温", "温度", "temp") || containsAny(unitLower, "℃", "°c")) {
            observed = metrics.maxTempC() != null ? metrics.maxTempC() : metrics.currentTempC();
            metricLabel = "气温";
        }

        if (observed == null) {
            return RuleEvaluation.notTriggered();
        }

        double threshold = rule.thresholdValue().doubleValue();
        String op = rule.operator() == null ? ">=" : rule.operator().trim();
        boolean matched = compare(observed, op, threshold);
        if (!matched) {
            return RuleEvaluation.notTriggered();
        }
        String unit = rule.unit() == null ? "" : rule.unit();
        String formattedObserved = formatNumber(observed) + unit;
        String reason = metricLabel + "实测/预报为 " + formattedObserved + "，触发阈值条件（" + op + " " + formatNumber(threshold) + unit + "）";
        return new RuleEvaluation(true, formattedObserved, reason);
    }

    private RuleEvaluation evaluateVisualOrSymptomRule(SignalRule rule, String signalKey, List<DiagnosisRecord> diagnoses) {
        if (diagnoses.isEmpty() || signalKey.isBlank()) {
            return RuleEvaluation.notTriggered();
        }
        List<String> keywords = symptomKeywordsFor(signalKey);
        List<String> matchedDiagnoses = new ArrayList<>();
        for (DiagnosisRecord diag : diagnoses) {
            if (!matchesCrop(rule.cropCode(), resolveCropCode(diag.crop()))) {
                continue;
            }
            String text = ((diag.summary() == null ? "" : diag.summary()) + " " + (diag.status() == null ? "" : diag.status()))
                    .toLowerCase(Locale.ROOT);
            boolean hit = false;
            for (String kw : keywords) {
                if (text.contains(kw.toLowerCase(Locale.ROOT))) {
                    hit = true;
                    break;
                }
            }
            if (hit) {
                String riskTag = diag.riskLevel() == null || diag.riskLevel().isBlank() ? "UNKNOWN" : diag.riskLevel();
                matchedDiagnoses.add(diag.diagnosisId() + "[" + riskTag + "]");
            }
        }
        if (matchedDiagnoses.isEmpty()) {
            return RuleEvaluation.notTriggered();
        }
        String observed = "命中 " + matchedDiagnoses.size() + " 条近期诊断记录";
        String reason = "近期诊断记录（" + String.join(", ", matchedDiagnoses.subList(0, Math.min(3, matchedDiagnoses.size())))
                + "）检出视觉/症状信号：" + signalKey;
        return new RuleEvaluation(true, observed, reason);
    }

    private SprayWindowAssessment assessSprayWindow(WeatherMetrics m) {
        if (!m.ready()) {
            return new SprayWindowAssessment("CAUTION", "暂无实时气象观测数据，建议施药前现场确认无雨、微风且避开高温时段");
        }
        List<String> avoidReasons = new ArrayList<>();
        if (isRainyCondition(m.condition())) {
            avoidReasons.add("当前天气为" + m.condition());
        }
        if (m.rainfall24h() != null && m.rainfall24h() >= 5.0) {
            avoidReasons.add("未来24h预计降雨 " + formatNumber(m.rainfall24h()) + "mm");
        }
        if (m.rainProb24h() != null && m.rainProb24h() >= 70) {
            avoidReasons.add("未来24h降水概率 " + m.rainProb24h() + "%");
        }
        if (m.windLevel() != null && m.windLevel() >= 5.0) {
            avoidReasons.add("风力达 " + formatNumber(m.windLevel()) + " 级（易发生药液漂移）");
        }
        if (m.maxTempC() != null && m.maxTempC() >= 35.0) {
            avoidReasons.add("最高气温达 " + formatNumber(m.maxTempC()) + "℃（高温易致药害）");
        }
        if (m.currentTempC() != null && m.currentTempC() <= 5.0) {
            avoidReasons.add("当前气温偏低（" + formatNumber(m.currentTempC()) + "℃）");
        }
        if (!avoidReasons.isEmpty()) {
            return new SprayWindowAssessment("AVOID", "不宜施药：" + String.join("；", avoidReasons));
        }

        List<String> cautionReasons = new ArrayList<>();
        if (m.rainfall24h() != null && m.rainfall24h() >= 1.0) {
            cautionReasons.add("未来24h有小雨（" + formatNumber(m.rainfall24h()) + "mm）");
        }
        if (m.rainProb24h() != null && m.rainProb24h() >= 40) {
            cautionReasons.add("未来24h降水概率 " + m.rainProb24h() + "%");
        }
        if (m.windLevel() != null && m.windLevel() >= 3.5) {
            cautionReasons.add("风力偏大（" + formatNumber(m.windLevel()) + " 级）");
        }
        if (m.maxTempC() != null && m.maxTempC() >= 30.0) {
            cautionReasons.add("日间高温 " + formatNumber(m.maxTempC()) + "℃，需避开正午选早晚施药");
        }
        if (m.consecutiveRainDays() != null && m.consecutiveRainDays() >= 2) {
            cautionReasons.add("近期连续阴雨 " + m.consecutiveRainDays() + " 天");
        }
        if (!cautionReasons.isEmpty()) {
            return new SprayWindowAssessment("CAUTION", "谨慎施药：" + String.join("；", cautionReasons));
        }

        return new SprayWindowAssessment("OPTIMAL", "适宜施药：天气平稳、风力较小且未来24h无明显降雨风险");
    }

    private List<String> evaluateMemoryAlerts(Map<String, String> confirmedMemories) {
        if (confirmedMemories == null || confirmedMemories.isEmpty()) {
            return List.of();
        }
        List<String> alerts = new ArrayList<>();
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));

        String cert = confirmedMemories.get("quality_certification");
        if (cert != null && !cert.isBlank()) {
            alerts.add("[果园认证约束] 已确认认证：" + cert + "，施药与肥药方案须优先符合对应认证标准，禁止推荐超标准高毒高残药剂。");
        }

        String lastSpray = confirmedMemories.get("last_spray_event");
        if (lastSpray != null && !lastSpray.isBlank()) {
            LocalDate sprayDate = CopilotMemoryProposalService.parseApproximateDate(lastSpray, today);
            long daysSince = sprayDate == null ? -1 : ChronoUnit.DAYS.between(sprayDate, today);
            boolean limeSulfur = containsAny(lastSpray.toLowerCase(Locale.ROOT), "石硫合剂", "lime sulfur", "硫磺");
            if (limeSulfur && (sprayDate == null || (daysSince >= 0 && daysSince <= 20))) {
                alerts.add("[石硫合剂/混配高危预警] 近期施药记录（" + lastSpray
                        + (daysSince >= 0 ? "，距今 " + daysSince + " 天" : "")
                        + "）处于 20 天安全间隔期内，严禁混用或短期连用酸性/常规杀菌剂、铜制剂、机油乳剂及叶面肥。");
            } else if (daysSince >= 0 && daysSince <= 20) {
                alerts.add("[近期施药提醒] 20天内施药记录：" + lastSpray + "（距今 " + daysSince
                        + " 天），请核验药剂轮换与混配兼容性，避免重复用药或药害。");
            } else {
                alerts.add("[历史施药参考] 上次施药记录：" + lastSpray + "。");
            }
        }

        String harvestWindow = confirmedMemories.get("expected_harvest_window");
        if (harvestWindow != null && !harvestWindow.isBlank()) {
            LocalDate harvestDate = CopilotMemoryProposalService.parseHarvestDate(harvestWindow, today);
            if (harvestDate != null) {
                long daysToHarvest = ChronoUnit.DAYS.between(today, harvestDate);
                if (daysToHarvest >= -7 && daysToHarvest <= 20) {
                    alerts.add("[采前安全间隔期(PHI)高危预警] 预计采收期（" + harvestWindow + "，约 " + harvestDate
                            + "，距采收 " + Math.max(0, daysToHarvest)
                            + " 天）已进入 20 天采前红线窗口，未经登记标签 PHI 核验禁止推荐化学喷药，优先物理/生物与采前管理措施。");
                } else {
                    alerts.add("[预计采收窗口] " + harvestWindow + "（预计 " + harvestDate + "，请提前规划采前安全间隔期 PHI）。");
                }
            } else {
                alerts.add("[预计采收窗口] " + harvestWindow + "（用药前请核验采前安全间隔期 PHI）。");
            }
        }
        return alerts;
    }

    private String buildPromptSummary(
            int farmId,
            String cropHint,
            String resolvedCrop,
            int allActiveCount,
            List<Map<String, Object>> triggeredRules,
            SprayWindowAssessment sprayWindow,
            WeatherMetrics metrics,
            List<DiagnosisRecord> diagnoses,
            List<String> memoryAlerts) {
        StringBuilder sb = new StringBuilder();
        sb.append("[农艺策略引擎评估] 农场#").append(farmId);
        if (cropHint != null && !cropHint.isBlank()) {
            sb.append(" | 作物: ").append(cropHint.trim());
            if (resolvedCrop != null && !resolvedCrop.equalsIgnoreCase(cropHint.trim())) {
                sb.append("(").append(resolvedCrop).append(")");
            }
        }
        sb.append(" | 今日施药窗口: ").append(sprayWindow.level())
                .append("（").append(sprayWindow.reason()).append("）");

        if (metrics.ready()) {
            sb.append("\n气象实况: ");
            List<String> parts = new ArrayList<>();
            if (metrics.condition() != null && !metrics.condition().isBlank()) parts.add(metrics.condition());
            if (metrics.currentTempC() != null) parts.add("当前" + formatNumber(metrics.currentTempC()) + "℃");
            if (metrics.maxTempC() != null) parts.add("最高" + formatNumber(metrics.maxTempC()) + "℃");
            if (metrics.windPowerRaw() != null && !metrics.windPowerRaw().isBlank()) parts.add("风力" + metrics.windPowerRaw());
            if (metrics.rainfall14d() != null) parts.add("14天降雨" + formatNumber(metrics.rainfall14d()) + "mm");
            if (metrics.consecutiveRainDays() != null && metrics.consecutiveRainDays() > 0) {
                parts.add("连续降雨" + metrics.consecutiveRainDays() + "天");
            }
            sb.append(String.join("，", parts));
        }

        long highRiskCount = diagnoses.stream()
                .filter(d -> d.riskLevel() != null && containsAny(d.riskLevel().toUpperCase(Locale.ROOT), "HIGH", "CRITICAL", "高"))
                .count();
        sb.append("\n规则命中: ").append(triggeredRules.size()).append("/").append(allActiveCount).append(" 条活跃规则");
        if (!diagnoses.isEmpty()) {
            sb.append("（近期诊断 ").append(diagnoses.size()).append(" 条，其中高风险 ").append(highRiskCount).append(" 条）");
        }

        if (!triggeredRules.isEmpty()) {
            int limit = Math.min(5, triggeredRules.size());
            for (int i = 0; i < limit; i++) {
                Map<String, Object> r = triggeredRules.get(i);
                sb.append("\n- [").append(r.get("signalKey")).append("] ")
                        .append(r.get("triggerReason")).append("。研判：")
                        .append(r.get("judgement"));
                Object rec = r.get("recommendation");
                if (rec != null && !String.valueOf(rec).isBlank()) {
                    sb.append(" 建议：").append(rec);
                }
            }
        }
        if (memoryAlerts != null && !memoryAlerts.isEmpty()) {
            sb.append("\n已确认果园记忆联动预警:");
            for (String alert : memoryAlerts) {
                sb.append("\n- ").append(alert);
            }
        }
        return sb.toString();
    }

    private List<String> symptomKeywordsFor(String signalKey) {
        List<String> keywords = new ArrayList<>();
        keywords.add(signalKey);
        if (signalKey.contains("黄化") || signalKey.contains("黄叶")) {
            keywords.addAll(List.of("黄化", "发黄", "黄叶", "失绿", "褪绿", "yellowing"));
        }
        if (signalKey.contains("病斑")) {
            keywords.addAll(List.of("病斑", "褐斑", "黑斑", "斑点", "叶斑", "穿孔", "炭疽", "疮痂", "spot", "lesion"));
        }
        if (signalKey.contains("卷叶")) {
            keywords.addAll(List.of("卷叶", "缩叶", "皱缩"));
        }
        if (signalKey.contains("落果")) {
            keywords.addAll(List.of("落果", "裂果", "烂果"));
        }
        if (signalKey.contains("流胶")) {
            keywords.addAll(List.of("流胶", "树脂病"));
        }
        return keywords;
    }

    private boolean matchesCrop(String ruleCropCode, String resolvedCrop) {
        if (ruleCropCode == null || ruleCropCode.isBlank()) {
            return true;
        }
        if (resolvedCrop == null || resolvedCrop.isBlank()) {
            return true;
        }
        return ruleCropCode.trim().equalsIgnoreCase(resolvedCrop.trim());
    }

    private String resolveCropCode(String cropHint) {
        if (cropHint == null || cropHint.isBlank()) {
            return null;
        }
        String lower = cropHint.trim().toLowerCase(Locale.ROOT);
        if (containsAny(lower, "plum", "脆李", "青脆李", "巫山脆李", "蜂糖李", "李子", "李树")) {
            return "plum";
        }
        if (containsAny(lower, "citrus", "柑橘", "春见", "耙耙柑", "脐橙", "橘橙", "沃柑", "砂糖橘", "爱媛", "橘", "橙")) {
            return "citrus";
        }
        if (containsAny(lower, "rice", "水稻", "稻谷", "稻田")) {
            return "rice";
        }
        return lower;
    }

    private boolean compare(double observed, String operator, double threshold) {
        return switch (operator) {
            case ">=" -> observed >= threshold;
            case ">" -> observed > threshold;
            case "<=" -> observed <= threshold;
            case "<" -> observed < threshold;
            case "=", "==" -> Math.abs(observed - threshold) < 1e-6;
            case "!=" -> Math.abs(observed - threshold) >= 1e-6;
            default -> observed >= threshold;
        };
    }

    private boolean isRainyDay(WeatherForecastDay day) {
        if (day == null) return false;
        if (day.precipitationMm() != null && day.precipitationMm() > 0.5) return true;
        if (day.precipitationProbability() != null && day.precipitationProbability() >= 60) return true;
        return isRainyCondition(day.condition());
    }

    private boolean isRainyCondition(String condition) {
        if (condition == null || condition.isBlank()) return false;
        return containsAny(condition.toLowerCase(Locale.ROOT), "雨", "雪", "雷", "暴", "rain", "storm", "drizzle", "shower");
    }

    private Double parseFirstDouble(String raw) {
        if (raw == null || raw.isBlank()) return null;
        Matcher m = NUMBER_PATTERN.matcher(raw);
        if (m.find()) {
            try {
                return Double.parseDouble(m.group());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private Double parseMaxDouble(String raw) {
        if (raw == null || raw.isBlank()) return null;
        Matcher m = NUMBER_PATTERN.matcher(raw);
        Double max = null;
        while (m.find()) {
            try {
                double val = Double.parseDouble(m.group());
                if (max == null || val > max) {
                    max = val;
                }
            } catch (NumberFormatException ignored) {
                // ignore malformed token
            }
        }
        return max;
    }

    private boolean containsAny(String text, String... tokens) {
        if (text == null || text.isEmpty()) return false;
        for (String token : tokens) {
            if (text.contains(token)) return true;
        }
        return false;
    }

    private String safeUpper(String s) {
        return s == null ? "" : s.trim().toUpperCase(Locale.ROOT);
    }

    private String formatNumber(double value) {
        if (Math.abs(value - Math.rint(value)) < 1e-6) {
            return String.valueOf((long) Math.rint(value));
        }
        return String.format(Locale.ROOT, "%.1f", value);
    }

    private record SignalRule(
            String ruleId,
            String cropCode,
            String stageCode,
            String signalType,
            String signalKey,
            String operator,
            BigDecimal thresholdValue,
            String unit,
            String judgement,
            String recommendation,
            String sourceRef,
            int priority
    ) {}

    private record DiagnosisRecord(
            String diagnosisId,
            String fieldId,
            String crop,
            String status,
            String riskLevel,
            Double confidence,
            String summary,
            String mode,
            String createdAt
    ) {}

    private record WeatherMetrics(
            boolean ready,
            Double currentTempC,
            Double maxTempC,
            Double minTempC,
            Double humidityPct,
            Double windLevel,
            String windPowerRaw,
            String condition,
            Double rainfall14d,
            Double rainfall24h,
            Integer rainProb24h,
            Integer consecutiveRainDays
    ) {
        Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("ready", ready);
            map.put("currentTempC", currentTempC);
            map.put("maxTempC", maxTempC);
            map.put("minTempC", minTempC);
            map.put("humidityPct", humidityPct);
            map.put("windLevel", windLevel);
            map.put("windPower", windPowerRaw);
            map.put("condition", condition);
            map.put("rainfall14d", rainfall14d);
            map.put("rainfallForecast24h", rainfall24h);
            map.put("rainfallProbability24h", rainProb24h);
            map.put("consecutiveRainDays", consecutiveRainDays);
            return map;
        }
    }

    private record RuleEvaluation(boolean triggered, String observedValue, String reason) {
        static RuleEvaluation notTriggered() {
            return new RuleEvaluation(false, null, null);
        }
    }

    private record SprayWindowAssessment(String level, String reason) {}
}
