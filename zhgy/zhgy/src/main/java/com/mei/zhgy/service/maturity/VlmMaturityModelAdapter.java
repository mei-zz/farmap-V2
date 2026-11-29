package com.mei.zhgy.service.maturity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mei.zhgy.service.ai.AiTaskType;
import com.mei.zhgy.service.ai.ModelCallRequest;
import com.mei.zhgy.service.ai.ModelCallResult;
import com.mei.zhgy.service.ai.ModelGateway;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Default maturity adapter backed by the existing vision-capable model gateway.
 * The model only reports visible fruit counts and a conservative confidence;
 * percentages are calculated by the backend so the model cannot invent them.
 */
@Service
public class VlmMaturityModelAdapter implements MaturityModelAdapter {
    private static final Set<String> STAGES = Set.of(
            "UNRIPE", "TURNING", "RIPE", "OVER_RIPE", "MIXED", "UNKNOWN");
    private static final List<String> COUNT_STAGES = List.of(
            "UNRIPE", "TURNING", "RIPE", "OVER_RIPE");

    private final ModelGateway gateway;
    private final ObjectMapper json;

    public VlmMaturityModelAdapter(ModelGateway gateway, ObjectMapper json) {
        this.gateway = gateway;
        this.json = json;
    }

    @Override
    public Inference infer(String imageUrl, String kind, String crop) {
        if (imageUrl == null || imageUrl.isBlank()) return unknown("没有可分析的画面");
        if (kind != null && !"MATURITY".equalsIgnoreCase(kind)) {
            return unknown("当前适配器只处理成熟度识别");
        }

        String instruction = "你是脆李成熟度分级助手。只根据图片中清晰可见的果实外观判断，不要猜测画面之外。"
                + "返回严格 JSON：{\"stage\":\"UNRIPE|TURNING|RIPE|OVER_RIPE|MIXED|UNKNOWN\","
                + "\"reason\":\"可见证据\",\"subjectVisible\":true,\"imageClear\":true,"
                + "\"fruitVisible\":true,\"visibleFruitCount\":0,"
                + "\"stageCounts\":{\"UNRIPE\":0,\"TURNING\":0,\"RIPE\":0,\"OVER_RIPE\":0},"
                + "\"confidence\":0.0,\"imageQuality\":0.0}。"
                + "规则：stageCounts 是清晰可见果实的数量，不是百分比，四个数之和应等于 visibleFruitCount；"
                + "画面模糊、逆光、遮挡或距离过远时，降低 imageQuality 和 confidence，必要时 stage 返回 UNKNOWN；"
                + "没有清晰果实时 fruitVisible 必须为 false 且 stage 必须为 UNKNOWN；"
                + "多种明显阶段同框时 stage 用 MIXED，并在 stageCounts 中分别计数；"
                + "reason 只描述可见证据，不要输出百分比或化学指标；无法可靠判断时返回 UNKNOWN。"
                + (crop == null || crop.isBlank() ? "" : "地块登记作物仅供参考：" + crop + "。");

        try {
            ModelCallResult result = gateway.complete(ModelCallRequest.builder()
                    .taskType(AiTaskType.IMAGE_UNDERSTANDING)
                    .requestId(UUID.randomUUID().toString())
                    .structuredOutput(true)
                    .imageUrls(List.of(imageUrl))
                    .systemPrompt(instruction)
                    .userPrompt("分析这张摄像头画面。只统计清晰可见的果实，不要编造。")
                    .context(Map.of("imageCount", 1, "maxOutputTokens", 500))
                    .build());
            return parse(result);
        } catch (Exception error) {
            return unknown("视觉识别不可用");
        }
    }

    private Inference parse(ModelCallResult result) {
        if (result == null || !result.isSuccess() || result.getContent() == null || result.getContent().isBlank()) {
            return unknown("视觉识别不可用");
        }
        if (result.getSelectedModel() != null) {
            String model = result.getSelectedModel().toLowerCase(Locale.ROOT);
            if (!model.equals("deepseek-v4.1-flash") && !model.startsWith("qwen3-vl-")) {
                return unknown("未确认当前模型具备图片识别能力");
            }
        }

        try {
            String text = result.getContent().trim()
                    .replaceFirst("^```(?:json)?\\s*", "")
                    .replaceFirst("\\s*```$", "");
            JsonNode node = json.readTree(text);
            String stage = node.path("stage").asText("UNKNOWN").trim().toUpperCase(Locale.ROOT);
            if (!STAGES.contains(stage)) return unknown("视觉识别结果无法解析");
            String reason = node.path("reason").asText("").trim();
            if (reason.isBlank() || reason.length() > 500 || reason.matches(".*[0-9０-９]+\\s*[%％].*")) {
                return unknown("视觉证据不足或结果格式不可靠");
            }

            boolean subjectVisible = node.path("subjectVisible").asBoolean(false);
            boolean imageClear = node.path("imageClear").asBoolean(false);
            boolean fruitVisible = node.path("fruitVisible").asBoolean(false);
            double imageQuality = number(node, "imageQuality", -1);
            double confidence = number(node, "confidence", -1);
            if (imageQuality < 0) imageQuality = imageClear ? 0.82 : 0.18;
            if (confidence < 0) confidence = "UNKNOWN".equals(stage) ? 0 : (fruitVisible ? 0.7 : 0.3);
            imageQuality = clamp(imageQuality);
            confidence = clamp(confidence);

            Map<String, Double> counts = new LinkedHashMap<>();
            for (String bucket : COUNT_STAGES) counts.put(bucket, 0D);
            JsonNode countNode = node.path("stageCounts");
            double totalCount = 0;
            if (countNode.isObject()) {
                for (String bucket : COUNT_STAGES) {
                    double count = Math.max(0, number(countNode, bucket, 0));
                    counts.put(bucket, count);
                    totalCount += count;
                }
            }
            int visibleFruitCount = (int) Math.round(Math.max(0, number(node, "visibleFruitCount", totalCount)));

            // A recognized stage without per-bucket counts is represented as a
            // single observation; percentages are still calculated server-side.
            if (totalCount <= 0 && !"UNKNOWN".equals(stage)) {
                if ("MIXED".equals(stage)) {
                    for (String bucket : COUNT_STAGES) counts.put(bucket, 25D);
                    totalCount = 100;
                } else {
                    counts.put(stage, 100D);
                    totalCount = 100;
                }
            }

            if ("UNKNOWN".equals(stage) || !subjectVisible || !imageClear || !fruitVisible) {
                return new Inference("UNKNOWN", "无法判断", reason, "UNKNOWN",
                        imageQuality, "UNKNOWN".equals(stage) ? 0 : confidence,
                        emptyPercentages(), visibleFruitCount);
            }

            Map<String, Double> percentages = new LinkedHashMap<>();
            double sum = 0;
            for (String bucket : COUNT_STAGES) {
                double value = counts.getOrDefault(bucket, 0D);
                percentages.put(bucket, value);
                sum += value;
            }
            if (sum <= 0) return unknown("视觉证据不足或结果格式不可靠");
            for (String bucket : COUNT_STAGES) {
                percentages.put(bucket, round1(percentages.get(bucket) / sum * 100D));
            }
            if (visibleFruitCount <= 0) visibleFruitCount = (int) Math.round(sum);

            String label = label(stage);
            return new Inference(stage, label, reason, "SUCCESS",
                    imageQuality, confidence, percentages, visibleFruitCount);
        } catch (Exception error) {
            return unknown("视觉识别结果无法解析");
        }
    }

    private static Map<String, Double> emptyPercentages() {
        Map<String, Double> result = new LinkedHashMap<>();
        for (String bucket : COUNT_STAGES) result.put(bucket, 0D);
        return result;
    }

    private static Inference unknown(String reason) {
        return new Inference("UNKNOWN", "无法判断", reason, "UNKNOWN",
                0.15, 0, emptyPercentages(), 0);
    }

    private static String label(String stage) {
        return switch (stage) {
            case "UNRIPE" -> "未成熟";
            case "TURNING" -> "转色中";
            case "RIPE" -> "外观成熟";
            case "OVER_RIPE" -> "过熟";
            case "MIXED" -> "阶段混合";
            default -> "无法判断";
        };
    }

    private static double number(JsonNode node, String field, double fallback) {
        if (node == null) return fallback;
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return fallback;
        if (value.isNumber()) return value.asDouble();
        if (value.isTextual()) {
            try {
                return Double.parseDouble(value.asText().trim());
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
}
