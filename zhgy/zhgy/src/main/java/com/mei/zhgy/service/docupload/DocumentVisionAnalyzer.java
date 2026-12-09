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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
            - 英文或中英双语农业文档中，entities 的 name 必须同时包含中文规范名与英文原名（如 "李小食心虫 (Plum Fruit Moth)"、"褐腐病 (Brown Rot)"、"细菌性穿孔病 (Bacterial Canker)"），以便跨语种知识图谱检索。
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

    @Value("${farmap.doc-ingest.vlm.timeout-ms:35000}")
    private int timeoutMs = 35000;

    @Value("${farmap.doc-ingest.vlm.max-tokens:${FARMAP_DOC_VLM_MAX_TOKENS:2400}}")
    private int maxOutputTokens = 2400;

    @Value("${farmap.ai.opencode.url:https://opencode.ai/inference/go/openai/v1/chat/completions}")
    private String openCodeUrl = "https://opencode.ai/inference/go/openai/v1/chat/completions";

    @Value("${farmap.ai.opencode.api-key:}")
    private String openCodeApiKey = "";

    public String getActiveModelLabel() {
        return provider + ":" + vlmModel;
    }

    public int getMaxOutputTokens() {
        return Math.max(1024, Math.min(4096, maxOutputTokens));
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

            String raw = callVisionChat(MEDIA_ANALYSIS_PROMPT, prompt.toString(), dataUrl, getMaxOutputTokens());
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
            String raw = callVisionChat(PAGE_OCR_PROMPT, "请识别第 " + pageNum + " 页的全部文字、表格和关键视觉标注。", dataUrl, getMaxOutputTokens());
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
            String raw = callVisionChat(system, user.toString(), imageUrlOrDataUrl, getMaxOutputTokens());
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

    public MediaAnalysisResult parseMediaJson(String raw, String captionFallback) {
        String safeFallback = captionFallback == null ? "" : captionFallback.trim();
        try {
            String cleaned = stripFences(raw);
            JsonNode node = mapper.readTree(cleaned);
            String typeRaw = node.path("media_type").asText("PHOTO").trim().toUpperCase(Locale.ROOT);
            String mediaType = switch (typeRaw) {
                case "CHART", "DIAGRAM", "TABLE", "PHOTO" -> typeRaw;
                default -> "PHOTO";
            };
            String caption = node.path("caption").asText("").trim();
            if (caption.isEmpty()) caption = safeFallback;
            // Refine PHOTO if explicit caption clearly denotes CHART or DIAGRAM
            if ("PHOTO".equals(mediaType)) {
                String hinted = inferMediaTypeFromText(caption, "");
                if (!"PHOTO".equals(hinted)) mediaType = hinted;
            }
            String desc = node.path("detailed_description").asText("").trim();
            if (desc.isEmpty()) desc = safeFallback.isEmpty() ? "文档图表/视觉素材" : safeFallback;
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
                    if (!name.isEmpty() && name.length() <= 80) {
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
            return rescueTruncatedMediaJson(raw, safeFallback);
        }
    }

    /**
     * Resilient field-level extractor when a VLM JSON response is truncated mid-output.
     * Guarantees raw `{ "media_type": ...` JSON fragments NEVER leak into retrieval chunks or UI cards.
     */
    private MediaAnalysisResult rescueTruncatedMediaJson(String raw, String captionFallback) {
        String text = raw == null ? "" : raw.trim();
        if (text.startsWith("```")) {
            int nl = text.indexOf('\n');
            if (nl > 0) text = text.substring(nl + 1).trim();
            if (text.endsWith("```")) text = text.substring(0, text.length() - 3).trim();
        }
        String rescuedType = extractJsonStringField(text, "media_type").toUpperCase(Locale.ROOT);
        String mediaType = switch (rescuedType) {
            case "CHART", "DIAGRAM", "TABLE", "PHOTO" -> rescuedType;
            default -> inferMediaTypeFromText(captionFallback, "");
        };
        String caption = extractJsonStringField(text, "caption");
        if (caption.isBlank()) caption = captionFallback;
        if ("PHOTO".equals(mediaType) && !caption.isBlank()) {
            String hinted = inferMediaTypeFromText(caption, "");
            if (!"PHOTO".equals(hinted)) mediaType = hinted;
        }
        String desc = extractJsonStringField(text, "detailed_description");
        String ocr = extractJsonStringField(text, "ocr_text");
        List<String> keyPoints = extractJsonStringArray(text, "key_points");
        List<ExtractedEntity> entities = extractRescuedEntities(text);
        List<ExtractedRelation> relations = extractRescuedRelations(text);

        String structJson = null;
        if (!keyPoints.isEmpty()) {
            try {
                structJson = mapper.writeValueAsString(Map.of("key_points", keyPoints, "rescued", true));
            } catch (Exception ignored) { /* best effort */ }
        }
        if (desc.isBlank()) {
            StringBuilder composed = new StringBuilder();
            if (!caption.isBlank()) composed.append(caption);
            if (!keyPoints.isEmpty()) {
                if (composed.length() > 0) composed.append("。核心要点：");
                composed.append(String.join("；", keyPoints));
            } else if (!ocr.isBlank()) {
                if (composed.length() > 0) composed.append("。识别文本：");
                composed.append(ocr.length() > 300 ? ocr.substring(0, 300) : ocr);
            }
            if (composed.length() > 0) {
                desc = composed.toString();
            } else if (!looksLikeJsonFragment(text)) {
                desc = text.length() > 800 ? text.substring(0, 800) : text;
            } else {
                desc = captionFallback.isBlank() ? "文档图表/视觉素材（VLM 截断输出已自动清洗）" : captionFallback;
            }
        }
        return new MediaAnalysisResult(mediaType, caption, desc, structJson, ocr, entities, relations, getActiveModelLabel());
    }

    private static boolean looksLikeJsonFragment(String s) {
        if (s == null) return false;
        String t = s.trim();
        return t.startsWith("{") || t.contains("\"media_type\"") || t.contains("\"detailed_description\"") || t.contains("\"structured_data\"");
    }

    private static String extractJsonStringField(String json, String fieldName) {
        if (json == null || json.isEmpty()) return "";
        Pattern p = Pattern.compile("\"" + Pattern.quote(fieldName) + "\"\\s*:\\s*\"");
        Matcher m = p.matcher(json);
        if (!m.find()) return "";
        int i = m.end();
        StringBuilder sb = new StringBuilder();
        boolean escaped = false;
        while (i < json.length()) {
            char c = json.charAt(i++);
            if (escaped) {
                switch (c) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case '"', '\\', '/' -> sb.append(c);
                    case 'u' -> {
                        if (i + 4 <= json.length()) {
                            String hex = json.substring(i, i + 4);
                            try { sb.append((char) Integer.parseInt(hex, 16)); i += 4; }
                            catch (NumberFormatException ignored) { sb.append("\\u"); }
                        }
                    }
                    default -> sb.append(c);
                }
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                break;
            } else {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    private static List<String> extractJsonStringArray(String json, String fieldName) {
        List<String> items = new ArrayList<>();
        if (json == null || json.isEmpty()) return items;
        Pattern p = Pattern.compile("\"" + Pattern.quote(fieldName) + "\"\\s*:\\s*\\[");
        Matcher m = p.matcher(json);
        if (!m.find()) return items;
        int i = m.end();
        while (i < json.length() && items.size() < 20) {
            while (i < json.length() && (Character.isWhitespace(json.charAt(i)) || json.charAt(i) == ',')) i++;
            if (i >= json.length() || json.charAt(i) == ']') break;
            if (json.charAt(i) != '"') break;
            i++; // skip opening quote
            StringBuilder sb = new StringBuilder();
            boolean escaped = false;
            boolean closed = false;
            while (i < json.length()) {
                char c = json.charAt(i++);
                if (escaped) {
                    if (c == 'n') sb.append(' ');
                    else if (c == 't') sb.append(' ');
                    else sb.append(c);
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    closed = true;
                    break;
                } else {
                    sb.append(c);
                }
            }
            String val = sb.toString().trim();
            if (!val.isEmpty() && (closed || val.length() >= 4)) {
                items.add(val);
            }
            if (!closed) break;
        }
        return items;
    }

    private List<ExtractedEntity> extractRescuedEntities(String json) {
        List<ExtractedEntity> list = new ArrayList<>();
        if (json == null || !json.contains("\"entities\"")) return list;
        Pattern p = Pattern.compile("\\{\\s*\"name\"\\s*:\\s*\"([^\"\\\\]{1,80})\"\\s*,\\s*\"category\"\\s*:\\s*\"([^\"\\\\]{1,32})\"\\s*\\}");
        Matcher m = p.matcher(json);
        while (m.find() && list.size() < 24) {
            String name = m.group(1).trim();
            if (!name.isEmpty()) list.add(new ExtractedEntity(name, normalizeCategory(m.group(2))));
        }
        return list;
    }

    private List<ExtractedRelation> extractRescuedRelations(String json) {
        List<ExtractedRelation> list = new ArrayList<>();
        if (json == null || !json.contains("\"relations\"")) return list;
        Pattern p = Pattern.compile("\\{\\s*\"source\"\\s*:\\s*\"([^\"\\\\]{1,80})\"\\s*,\\s*\"relation\"\\s*:\\s*\"([^\"\\\\]{1,40})\"\\s*,\\s*\"target\"\\s*:\\s*\"([^\"\\\\]{1,80})\"\\s*\\}");
        Matcher m = p.matcher(json);
        while (m.find() && list.size() < 24) {
            list.add(new ExtractedRelation(m.group(1).trim(), m.group(2).trim(), m.group(3).trim()));
        }
        return list;
    }

    private MediaAnalysisResult fallbackAnalysis(String captionHint, String surroundingText) {
        String cleanCaption = DocumentLayoutExtractor.sanitizeControlChars(captionHint).trim();
        // Strip Markdown table pipe rows from surrounding context so whole-page tables don't pollute image descriptions (N3)
        String cleanSurrounding = stripTableLines(DocumentLayoutExtractor.sanitizeControlChars(surroundingText));
        String inferredType = inferMediaTypeFromText(cleanCaption, cleanSurrounding);
        String desc;
        boolean captionIsDescriptive = cleanCaption.length() >= 4
                && !cleanCaption.matches("(?i)^(?:图|附图|Fig\\.?|Figure)\\s*\\d*$");
        if (captionIsDescriptive && !cleanSurrounding.isBlank()) {
            String ctx = cleanSurrounding.replaceAll("\\s+", " ").trim();
            if (ctx.length() > 160) ctx = ctx.substring(0, 160);
            desc = ctx.contains(cleanCaption) ? ctx : (cleanCaption + " · " + ctx);
        } else if (!cleanCaption.isEmpty()) {
            desc = cleanCaption;
        } else if (!cleanSurrounding.isBlank()) {
            String ctx = cleanSurrounding.replaceAll("\\s+", " ").trim();
            desc = ctx.length() > 160 ? ctx.substring(0, 160) : ctx;
        } else {
            desc = "文档视觉素材（待视觉模型深度解析）";
        }
        return new MediaAnalysisResult(inferredType, cleanCaption, desc, null, "", List.of(), List.of(), "fallback");
    }

    private static String stripTableLines(String raw) {
        if (raw == null || raw.isBlank()) return "";
        StringBuilder sb = new StringBuilder();
        for (String line : raw.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("|") || t.matches("^\\|[\\s:\\-|]+\\|$")) continue;
            if (t.matches("^(?:表|附表|Table)\\s*[0-9]*.*")) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(t);
        }
        return sb.toString().trim();
    }

    /**
     * Deterministic rule classifier for 4 visual categories (PHOTO / CHART / DIAGRAM / TABLE)
     * used in offline/degraded mode and to prevent chart/diagram mislabeling as PHOTO.
     */
    public static String inferMediaTypeFromText(String captionHint, String surroundingText) {
        String cap = captionHint == null ? "" : captionHint.trim();
        String lowerCap = cap.toLowerCase(Locale.ROOT);
        String lowerSur = surroundingText == null ? "" : surroundingText.toLowerCase(Locale.ROOT);

        if (cap.matches("^(?:表|附表|Table)\\s*[0-9]+.*")
                || containsAny(lowerCap, "配比表", "对照表", "一览表", "参数表", "水肥表", "汇总表")) {
            return "TABLE";
        }
        if (containsAny(lowerCap, "折线图", "柱状图", "条形图", "饼图", "散点图", "雷达图", "热力图",
                "趋势图", "曲线图", "变化曲线", "统计图", "走势图", "分布图", "对比图",
                "chart", "plot", "graph", "histogram", "trend", "matplotlib")) {
            return "CHART";
        }
        if (containsAny(lowerCap, "流程图", "架构图", "拓扑图", "结构图", "示意图", "原理图",
                "轮换图", "路线图", "时间轴", "周期图", "思维导图", "diagram", "flowchart", "workflow", "architecture")) {
            return "DIAGRAM";
        }
        // Protect explicit photo captions (leaf/lesion/fruit/field photos) from being overridden by page context (N3)
        if (containsAny(lowerCap, "实拍", "照片", "病叶", "叶片", "病斑", "症状", "特写", "果面", "田间", "现场", "病果", "photo", "leaf", "lesion")) {
            return "PHOTO";
        }
        // Check surrounding context only when caption itself had no explicit photo or chart cues
        if (containsAny(lowerSur, "折线图", "柱状图", "条形图", "散点图", "趋势图", "曲线图", "统计图", "matplotlib", "降雨量与", "裂果率趋势")) {
            return "CHART";
        }
        if (containsAny(lowerSur, "流程图", "架构图", "拓扑图", "轮换示意图", "技术路线图")) {
            return "DIAGRAM";
        }
        return "PHOTO";
    }

    private static boolean containsAny(String hay, String... needles) {
        for (String n : needles) {
            if (hay.contains(n)) return true;
        }
        return false;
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
