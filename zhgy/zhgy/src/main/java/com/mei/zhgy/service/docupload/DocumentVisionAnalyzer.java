package com.mei.zhgy.service.docupload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Pluggable Document VLM Analyzer:
 * - Currently uses OpenCode GLM-5.3-flash (multimodal OpenAI-compatible chat completions)
 *   as requested until the user swaps in their locally fine-tuned Qwen3-VL-4B model
 *   by setting farmap.doc-ingest.vlm.provider=local-qwen3-vl.
 *
 * Handles:
 * 1) Visual element classification (PHOTO / CHART / DIAGRAM / TABLE) & structured data extraction
 * 2) Scanned page / image OCR (fast realtime lane)
 * 3) On-demand secondary fine-grained visual inspection ("按需二次看图")
 */
@Service
public class DocumentVisionAnalyzer {
    private static final Logger log = LoggerFactory.getLogger(DocumentVisionAnalyzer.class);

    private static final String MEDIA_ANALYSIS_PROMPT = """
            你是 FarMap 多模态文档视觉解析器（当前接入 GLM-5.3-flash）。请精准识别图片内容，并严格输出单个 JSON 对象（不要 markdown 代码块）：
            {
              "media_type": "PHOTO" | "CHART" | "DIAGRAM" | "TABLE",
              "caption": "简明标题（25字内）",
              "detailed_description": "详尽中文语义描述：若为实拍照片(PHOTO)重点描述作物部位、病斑/虫害/物候视觉特征；若为统计图表(CHART)描述坐标轴、曲线/柱状趋势与关键极值；若为流程图/架构图(DIAGRAM)按步骤还原节点与流向；若为表格(TABLE)概述表头与核心对比结论",
              "structured_data": { "columns": [], "rows": [], "key_points": [] },
              "ocr_text": "图片中可见的关键文字、数字或标签",
              "entities": [{"name": "实体名", "category": "phenology|disease|action|source"}],
              "relations": [{"source": "源实体", "relation": "关系词", "target": "目标实体"}]
            }
            注意：
            - 必须忠实于画面，严禁编造不存在的数据或药剂剂量。
            - 若为非农业文档图片，entities 与 relations 返回空数组 []。
            """;

    private static final String PAGE_OCR_PROMPT = """
            你是高精度文档 OCR 解析器。请逐段还原此页面中的所有文字内容；若页面包含表格，请用标准 Markdown 表格语法完整保留表头和数值；若页面包含图表或照片，请在对应位置用 [图示: ...] 简要标注其核心内容。直接输出正文，不要添加开场白。
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Value("${farmap.doc-ingest.vlm.provider:opencode}")
    private String provider = "opencode";

    @Value("${farmap.doc-ingest.vlm.model:glm-5.3-flash}")
    private String vlmModel = "glm-5.3-flash";

    @Value("${farmap.doc-ingest.vlm.local-url:http://127.0.0.1:8001/v1/chat/completions}")
    private String localUrl = "http://127.0.0.1:8001/v1/chat/completions";

    @Value("${farmap.doc-ingest.vlm.timeout-ms:25000}")
    private int timeoutMs = 25000;

    @Value("${farmap.ai.opencode.url:https://opencode.ai/inference/go/openai/v1/chat/completions}")
    private String openCodeUrl = "https://opencode.ai/inference/go/openai/v1/chat/completions";

    @Value("${farmap.ai.opencode.api-key:}")
    private String openCodeApiKey = "";

    public String getActiveModelLabel() {
        return provider + ":" + vlmModel;
    }

    public boolean isConfigured() {
        if ("local".equalsIgnoreCase(provider) || "local-qwen3-vl".equalsIgnoreCase(provider)) {
            return localUrl != null && !localUrl.isBlank();
        }
        return !resolveApiKey().isBlank();
    }

    /**
     * Analyzes an extracted document figure/photo/chart/diagram/table image.
     */
    public MediaAnalysisResult analyzeMedia(byte[] imageBytes, String mimeType, String captionHint,
                                            String surroundingText, String track) {
        String safeCaption = captionHint == null ? "" : captionHint.trim();
        if (imageBytes == null || imageBytes.length == 0 || !isConfigured()) {
            return fallbackAnalysis(safeCaption, surroundingText);
        }
        try {
            String dataUrl = toDataUrl(imageBytes, mimeType);
            StringBuilder prompt = new StringBuilder();
            prompt.append("轨道模式：").append(track == null ? "SESSION_ONLY" : track).append("\n");
            if (!safeCaption.isEmpty()) prompt.append("已知图注/标题：").append(safeCaption).append("\n");
            if (surroundingText != null && !surroundingText.isBlank()) {
                String ctx = surroundingText.trim();
                if (ctx.length() > 600) ctx = ctx.substring(0, 600);
                prompt.append("正文引用上下文：").append(ctx).append("\n");
            }
            prompt.append("请解析该图并输出指定 JSON。");

            String raw = callVisionChat(MEDIA_ANALYSIS_PROMPT, prompt.toString(), dataUrl, 900);
            if (raw == null || raw.isBlank()) {
                return fallbackAnalysis(safeCaption, surroundingText);
            }
            return parseMediaJson(raw, safeCaption);
        } catch (Exception ex) {
            log.warn("Document VLM analyzeMedia failed (model={}): {}", vlmModel, ex.getMessage());
            return fallbackAnalysis(safeCaption, surroundingText);
        }
    }

    /**
     * High-priority OCR for scanned PDF pages or standalone uploaded images.
     */
    public String ocrPage(byte[] pageImageBytes, String mimeType, int pageNum) {
        if (pageImageBytes == null || pageImageBytes.length == 0 || !isConfigured()) {
            return "";
        }
        try {
            String dataUrl = toDataUrl(pageImageBytes, mimeType);
            String raw = callVisionChat(PAGE_OCR_PROMPT, "请识别第 " + pageNum + " 页的全部文字、表格和关键视觉标注。", dataUrl, 1600);
            return raw == null ? "" : raw.trim();
        } catch (Exception ex) {
            log.warn("Document VLM ocrPage failed (page={}): {}", pageNum, ex.getMessage());
            return "";
        }
    }

    /**
     * On-demand secondary visual inspection ("按需二次看图") called by the Agent
     * when the user asks about fine visual details (colors, dashed lines, corners, lesions).
     */
    public String inspectVisualDetail(String imageUrlOrDataUrl, String userQuestion, String existingDescription) {
        if (imageUrlOrDataUrl == null || imageUrlOrDataUrl.isBlank() || !isConfigured()) {
            return "视觉模型暂不可用，当前仅可依据已提取的文字与结构化描述作答。";
        }
        try {
            String system = "你是 FarMap 农事与文档高精度视觉复核模型（" + vlmModel + "）。请直接观察原图并针对用户的视觉细节追问给出客观、精确的中文回答，禁止臆测图中看不清的数值。";
            StringBuilder user = new StringBuilder();
            user.append("用户追问：").append(userQuestion == null ? "请详细观察图中关键细节" : userQuestion.trim());
            if (existingDescription != null && !existingDescription.isBlank()) {
                user.append("\n已有初步描述供参考：").append(existingDescription.trim());
            }
            String raw = callVisionChat(system, user.toString(), imageUrlOrDataUrl, 900);
            return raw == null || raw.isBlank() ? "未能从原图识别出更多有效细节。" : raw.trim();
        } catch (Exception ex) {
            log.warn("On-demand secondary visual inspection failed: {}", ex.getMessage());
            return "二次看图调用超时或失败：" + ex.getMessage();
        }
    }

    private String callVisionChat(String systemPrompt, String userPrompt, String imageUrlOrDataUrl, int maxTokens) throws Exception {
        boolean useLocal = "local".equalsIgnoreCase(provider) || "local-qwen3-vl".equalsIgnoreCase(provider);
        String endpoint = useLocal ? localUrl : openCodeUrl;
        String apiKey = resolveApiKey();

        List<Map<String, Object>> userContent = List.of(
                Map.of("type", "text", "text", userPrompt),
                Map.of("type", "image_url", "image_url", Map.of("url", imageUrlOrDataUrl))
        );

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", vlmModel);
        body.put("temperature", 0.1);
        body.put("max_tokens", maxTokens);
        if (!useLocal) {
            body.put("thinking", Map.of("type", "disabled"));
        }
        body.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userContent)
        ));

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofMillis(Math.max(5000, timeoutMs)))
                .header("Content-Type", "application/json")
                .header("User-Agent", "FarMap/1.0")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        if (!useLocal && !apiKey.isBlank()) {
            reqBuilder.header("Authorization", "Bearer " + apiKey);
            reqBuilder.header("x-opencode-session", "doc-vlm-" + UUID.randomUUID());
        }

        HttpResponse<String> resp = http.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200 || resp.body() == null) {
            log.warn("Document VLM HTTP {}: {}", resp.statusCode(),
                    resp.body() == null ? "" : resp.body().substring(0, Math.min(200, resp.body().length())));
            return null;
        }
        JsonNode root = mapper.readTree(resp.body());
        return root.path("choices").path(0).path("message").path("content").asText("");
    }

    private MediaAnalysisResult parseMediaJson(String raw, String captionFallback) {
        try {
            String cleaned = stripFences(raw);
            JsonNode node = mapper.readTree(cleaned);
            String typeRaw = node.path("media_type").asText("PHOTO").trim().toUpperCase(Locale.ROOT);
            String mediaType = switch (typeRaw) {
                case "CHART", "DIAGRAM", "TABLE", "PHOTO" -> typeRaw;
                default -> "PHOTO";
            };
            String caption = node.path("caption").asText("").trim();
            if (caption.isEmpty()) caption = captionFallback;
            String desc = node.path("detailed_description").asText("").trim();
            if (desc.isEmpty()) desc = raw.trim();
            JsonNode structNode = node.path("structured_data");
            String structJson = (structNode.isMissingNode() || structNode.isNull())
                    ? null : mapper.writeValueAsString(structNode);
            String ocr = node.path("ocr_text").asText("").trim();

            List<ExtractedEntity> entities = new ArrayList<>();
            JsonNode entArr = node.path("entities");
            if (entArr.isArray()) {
                for (JsonNode e : entArr) {
                    String name = e.path("name").asText("").trim();
                    String cat = normalizeCategory(e.path("category").asText("source"));
                    if (!name.isEmpty() && name.length() <= 60) {
                        entities.add(new ExtractedEntity(name, cat));
                    }
                }
            }
            List<ExtractedRelation> relations = new ArrayList<>();
            JsonNode relArr = node.path("relations");
            if (relArr.isArray()) {
                for (JsonNode r : relArr) {
                    String s = r.path("source").asText("").trim();
                    String rel = r.path("relation").asText("").trim();
                    String t = r.path("target").asText("").trim();
                    if (!s.isEmpty() && !rel.isEmpty() && !t.isEmpty()) {
                        relations.add(new ExtractedRelation(s, rel, t));
                    }
                }
            }
            return new MediaAnalysisResult(mediaType, caption, desc, structJson, ocr, entities, relations, getActiveModelLabel());
        } catch (Exception ex) {
            return new MediaAnalysisResult(
                    "PHOTO", captionFallback, raw.trim(), null, "", List.of(), List.of(), getActiveModelLabel()
            );
        }
    }

    private MediaAnalysisResult fallbackAnalysis(String captionHint, String surroundingText) {
        String desc = !captionHint.isEmpty() ? captionHint
                : (surroundingText != null && !surroundingText.isBlank()
                ? surroundingText.substring(0, Math.min(200, surroundingText.length()))
                : "文档配图（待视觉增强）");
        return new MediaAnalysisResult("PHOTO", captionHint, desc, null, "", List.of(), List.of(), "fallback");
    }

    private String normalizeCategory(String cat) {
        String lower = cat == null ? "" : cat.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "phenology", "物候期" -> "phenology";
            case "disease", "pest", "病虫害" -> "disease";
            case "action", "operation", "农事措施" -> "action";
            default -> "source";
        };
    }

    private String toDataUrl(byte[] bytes, String mimeType) {
        String mt = (mimeType == null || mimeType.isBlank()) ? "image/jpeg" : mimeType;
        return "data:" + mt + ";base64," + Base64.getEncoder().encodeToString(bytes);
    }

    private String resolveApiKey() {
        String envKey = System.getenv("FARMAP_OPENCODE_API_KEY");
        if (envKey != null && !envKey.isBlank()) return envKey.trim();
        String alt = System.getenv("opencode_apikey");
        if (alt != null && !alt.isBlank()) return alt.trim();
        return openCodeApiKey == null ? "" : openCodeApiKey.trim();
    }

    private String stripFences(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.startsWith("```")) {
            int nl = t.indexOf('\n');
            if (nl > 0) t = t.substring(nl + 1);
            if (t.endsWith("```")) t = t.substring(0, t.length() - 3);
        }
        int start = t.indexOf('{');
        int end = t.lastIndexOf('}');
        if (start >= 0 && end > start) t = t.substring(start, end + 1);
        return t.trim();
    }

    public record ExtractedEntity(String name, String category) {}
    public record ExtractedRelation(String source, String relation, String target) {}
    public record MediaAnalysisResult(
            String mediaType,
            String caption,
            String detailedDescription,
            String structuredDataJson,
            String ocrText,
            List<ExtractedEntity> entities,
            List<ExtractedRelation> relations,
            String modelUsed
    ) {}
}
