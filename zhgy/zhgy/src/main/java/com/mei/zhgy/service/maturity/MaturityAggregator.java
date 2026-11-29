package com.mei.zhgy.service.maturity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Aggregates camera-level observations into a field-level maturity snapshot.
 * The weight is confidence × qualityScore so blurry, back-lit or uncertain
 * camera views contribute less than clear views.
 */
public final class MaturityAggregator {
    public static final List<String> STAGES = List.of("UNRIPE", "TURNING", "RIPE", "OVER_RIPE");

    private MaturityAggregator() {
    }

    public record Aggregate(
            String stage,
            Map<String, Double> stageCounts,
            double confidence,
            double qualityScore,
            int validCameras,
            int totalCameras
    ) {
    }

    public static Aggregate aggregate(List<Map<String, Object>> observations) {
        int total = observations == null ? 0 : observations.size();
        if (total == 0) return unknown(0);

        Map<String, Double> weightedCounts = new LinkedHashMap<>();
        for (String stage : STAGES) weightedCounts.put(stage, 0D);
        double totalWeight = 0;
        double weightedConfidence = 0;
        double weightedQuality = 0;
        int valid = 0;

        for (Map<String, Object> observation : observations) {
            if (observation == null || !"SUCCESS".equals(String.valueOf(observation.get("status")))) continue;
            double confidence = clamp(number(observation.get("confidence"), 0.6));
            double quality = clamp(number(observation.get("qualityScore"), 0.6));
            double weight = Math.max(0.01, confidence * quality);

            Map<String, Double> counts = stageCounts(observation);
            double sum = 0;
            for (String stage : STAGES) sum += Math.max(0, counts.getOrDefault(stage, 0D));
            if (sum <= 0) continue;

            for (String stage : STAGES) {
                double share = Math.max(0, counts.getOrDefault(stage, 0D)) / sum;
                weightedCounts.merge(stage, share * 100D * weight, Double::sum);
            }
            totalWeight += weight;
            weightedConfidence += confidence * weight;
            weightedQuality += quality * weight;
            valid++;
        }

        if (totalWeight <= 0) return unknown(total);

        double weightedTotal = 0;
        for (String stage : STAGES) weightedTotal += weightedCounts.getOrDefault(stage, 0D);
        Map<String, Double> percentages = new LinkedHashMap<>();
        for (String stage : STAGES) {
            percentages.put(stage, weightedTotal <= 0 ? 0D : round1(weightedCounts.get(stage) / weightedTotal * 100D));
        }

        String top = "UNKNOWN";
        double topShare = 0;
        double secondShare = 0;
        for (String stage : STAGES) {
            double share = percentages.getOrDefault(stage, 0D);
            if (share > topShare) {
                secondShare = topShare;
                topShare = share;
                top = stage;
            } else if (share > secondShare) {
                secondShare = share;
            }
        }
        String stage = topShare <= 0 ? "UNKNOWN" : topShare >= 50 ? top : secondShare > 0 ? "MIXED" : top;

        return new Aggregate(stage, percentages,
                round2(weightedConfidence / totalWeight),
                round2(weightedQuality / totalWeight),
                valid, total);
    }

    private static Map<String, Double> stageCounts(Map<String, Object> observation) {
        Map<String, Double> result = new LinkedHashMap<>();
        for (String stage : STAGES) result.put(stage, 0D);
        Object raw = observation.get("stageCounts");
        if (raw instanceof Map<?, ?> map) {
            double sum = 0;
            for (String stage : STAGES) {
                double value = Math.max(0, number(map.get(stage), 0));
                result.put(stage, value);
                sum += value;
            }
            if (sum > 0) return result;
        }
        String stage = String.valueOf(observation.getOrDefault("stage", "UNKNOWN"));
        if (STAGES.contains(stage)) {
            result.put(stage, 100D);
        } else if ("MIXED".equals(stage)) {
            for (String bucket : STAGES) result.put(bucket, 25D);
        }
        return result;
    }

    private static Aggregate unknown(int total) {
        Map<String, Double> percentages = new LinkedHashMap<>();
        for (String stage : STAGES) percentages.put(stage, 0D);
        return new Aggregate("UNKNOWN", percentages, 0, 0, 0, total);
    }

    private static double number(Object value, double fallback) {
        if (value instanceof Number number) return number.doubleValue();
        if (value instanceof String text) {
            try {
                return Double.parseDouble(text.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static double clamp(double value) {
        return Math.max(0, Math.min(1, value));
    }

    private static double round1(double value) {
        return Math.round(value * 10D) / 10D;
    }

    private static double round2(double value) {
        return Math.round(value * 100D) / 100D;
    }
}
