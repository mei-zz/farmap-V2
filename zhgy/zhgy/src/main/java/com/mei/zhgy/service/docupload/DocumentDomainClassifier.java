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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Two-stage Domain Relevance Gate (Fast Rule Pre-filter <5ms + OpenCode deepseek-v4.1-flash ~300-500ms)
 * with explicit user override semantics:
 * - requestedMode == SESSION_ONLY -> always SESSION_ONLY
 * - classified NON_AGRI -> locked to SESSION_ONLY (never pollutes overlay KG)
 * - classified AGRI_RELEVANT -> USER_OVERLAY unless user explicitly chose SESSION_ONLY
 */
@Service
public class DocumentDomainClassifier {
    private static final Logger log = LoggerFactory.getLogger(DocumentDomainClassifier.class);

    public static final String DOMAIN_AGRI = "AGRI_RELEVANT";
    public static final String DOMAIN_NON_AGRI = "NON_AGRI";
    public static final String TRACK_USER_OVERLAY = "USER_OVERLAY";
    public static final String TRACK_SESSION_ONLY = "SESSION_ONLY";
    public static final String MODE_AUTO = "AUTO";
    public static final String MODE_SESSION_ONLY = "SESSION_ONLY";
    public static final String MODE_USER_OVERLAY = "USER_OVERLAY";

    private static final List<String> PLUM_CORE_TERMS = List.of(
            "巫山脆李", "青脆李", "脆李", "蜂糖李", "李树", "李子", "李袋果病", "李红点病", "李实蜂", "李食蜂"
    );

    private static final List<String> PLUM_EN_TERMS = List.of(
            "wushan crisp plum", "crisp plum", "prunus salicina", "chinese plum", "plum orchard",
            "plum tree", "plum fruit", "plum", "monilinia fructicola", "monilinia",
            "brown rot", "shot-hole", "shot hole", "bacterial spot", "gummosis", "plum sawfly"
    );

    private static final List<String> AGRI_EN_LEXICON = List.of(
            "citrus", "orchard", "fungicide", "insecticide", "acaricide", "pesticide", "herbicide",
            "difenoconazole", "tebuconazole", "pyraclostrobin", "azoxystrobin", "mancozeb",
            "carbendazim", "thiophanate", "lime sulfur", "bordeaux mixture", "copper hydroxide",
            "fertilizer", "fertilization", "foliar spray", "fertigation", "phenology", "dormancy",
            "blossom", "bloom", "petal fall", "fruit set", "fruit cracking", "pre-harvest interval",
            "pruning", "thinning", "irrigation", "drainage", "soil moisture", "soil ph", "cultivar",
            "rootstock", "agronomy", "horticulture", "pest management", "disease control", "canopy",
            "yield", "harvest", "aphid", "spider mite", "fruit borer", "scale insect", "anthracnose",
            "leaf spot", "leaf blight", "powdery mildew", "canker", "lesion", "foliar",
            "leaf", "blight", "chlorosis", "pest", "disease", "crop", "fruit tree", "wushan"
    );

    private static final List<String> AGRI_LEXICON = List.of(
            // Phenology
            "物候期", "休眠期", "萌动期", "萌芽期", "露白期", "初花期", "盛花期", "谢花期",
            "幼果期", "坐果", "硬核期", "膨果期", "果实膨大期", "采收期", "采后期", "采后管理", "落叶期",
            // Diseases & Pests
            "细菌性穿孔病", "穿孔病", "褐腐病", "流胶病", "炭疽病", "褐锈病", "红蜘蛛", "叶螨",
            "食心虫", "蚜虫", "桑白蚧", "介壳虫", "病虫害", "病斑", "虫口", "越冬虫卵", "菌核",
            // Chemicals & Fertilizers & Soil
            "石硫合剂", "波尔多液", "代森锰锌", "吡唑醚菌酯", "苯醚甲环唑", "多菌灵", "铜制剂",
            "安全间隔期", "农药", "杀菌剂", "杀虫剂", "叶面肥", "水溶肥", "有机肥", "复混肥", "基肥", "追肥",
            "紫色土", "黄泥土", "土壤", "墒情", "积温", "滴灌", "水肥一体化",
            // Orchard Operations & General Agronomy
            "果园", "果树", "农事", "清园", "修剪", "拉枝", "疏果", "定果", "套袋", "控水", "裂果",
            "施药", "喷雾", "打药", "飞防", "植保", "农技", "种植", "栽培", "施肥", "深翻", "柑橘", "水稻", "亩产"
    );

    private static final String CLASSIFIER_PROMPT = """
            你是 FarMap 农业文档领域分流门禁（专精巫山脆李与通用农艺指导）。
            根据文档标题与前1500字摘要，判断该文档是否属于农业/果园/农艺/植保/肥药/气象土壤相关领域。
            仅输出严格 JSON（不要 markdown 代码块或多余文字）：
            {"domain":"AGRI_RELEVANT"|"NON_AGRI","crop_scope":"plum"|"general_agri"|"none","confidence":0.0~1.0,"reason":"不超过30字的中文理由"}
            判定规则：
            - 若涉及巫山脆李/脆李/李树种植、病虫害、肥药、物候、修剪、采收：domain="AGRI_RELEVANT", crop_scope="plum"。
            - 若涉及其他作物栽培、土壤肥料、农药规范、气象农业、果园机械或通用农艺：domain="AGRI_RELEVANT", crop_scope="general_agri"。
            - 若为财务报销、个人简历、法律合同、软件代码、通用商业报告、小说菜谱等非农业文档：domain="NON_AGRI", crop_scope="none"。
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @Value("${farmap.ai.opencode.enabled:true}")
    private boolean openCodeEnabled = true;

    @Value("${farmap.ai.opencode.url:https://opencode.ai/inference/go/openai/v1/chat/completions}")
    private String openCodeUrl = "https://opencode.ai/inference/go/openai/v1/chat/completions";

    @Value("${farmap.ai.opencode.api-key:}")
    private String openCodeApiKey = "";

    @Value("${farmap.doc-ingest.classifier.model:deepseek-v4.1-flash}")
    private String classifierModel = "deepseek-v4.1-flash";

    @Value("${farmap.doc-ingest.classifier.timeout-ms:6000}")
    private int timeoutMs = 6000;

    public ClassificationResult classify(String fileName, String extractedText, String requestedMode) {
        String normMode = normalizeMode(requestedMode);
        String title = fileName == null ? "" : fileName.trim();
        String head = extractedText == null ? "" : extractedText.trim();
        if (head.length() > 1500) head = head.substring(0, 1500);
        String combined = (title + "\n" + head).trim();

        // Stage 1: Deterministic rule pre-filter (<5 ms)
        RuleMatch rule = matchLexicon(combined);
        ClassificationResult raw;

        if (rule.plumHits.size() >= 1 && rule.totalScore >= 3) {
            raw = new ClassificationResult(
                    DOMAIN_AGRI, "plum", Math.min(0.98, 0.80 + 0.03 * rule.totalScore),
                    "RULE_STAGE1",
                    "命中脆李核心词：" + String.join("、", rule.previewTerms(4)),
                    TRACK_USER_OVERLAY, normMode, false
            );
        } else if (rule.totalScore >= 5) {
            String crop = rule.plumHits.isEmpty() ? "general_agri" : "plum";
            raw = new ClassificationResult(
                    DOMAIN_AGRI, crop, Math.min(0.95, 0.72 + 0.03 * rule.totalScore),
                    "RULE_STAGE1",
                    "高命中农艺词典：" + String.join("、", rule.previewTerms(4)),
                    TRACK_USER_OVERLAY, normMode, false
            );
        } else {
            // Stage 2: Lightweight semantic classification via OpenCode deepseek-v4.1-flash (~300-500ms)
            ClassificationResult llm = callSemanticClassifier(title, head);
            if (llm != null) {
                raw = llm;
            } else if (rule.totalScore >= 2) {
                String crop = rule.plumHits.isEmpty() ? "general_agri" : "plum";
                raw = new ClassificationResult(
                        DOMAIN_AGRI, crop, 0.68, "RULE_FALLBACK",
                        "命中农艺关键词：" + String.join("、", rule.previewTerms(3)),
                        TRACK_USER_OVERLAY, normMode, false
                );
            } else {
                raw = new ClassificationResult(
                        DOMAIN_NON_AGRI, "none", 0.85, "RULE_FALLBACK",
                        "未检测到农业/果园相关术语，自动隔离为当前会话临时上下文",
                        TRACK_SESSION_ONLY, normMode, false
                );
            }
        }

        return applyUserOverride(raw, normMode);
    }

    /** Applies explicit user mode override while locking NON_AGRI to SESSION_ONLY. */
    public ClassificationResult applyUserOverride(ClassificationResult base, String requestedMode) {
        String normMode = normalizeMode(requestedMode);
        if (MODE_SESSION_ONLY.equals(normMode)) {
            return new ClassificationResult(
                    base.domain(), base.cropScope(), base.confidence(), base.stage(),
                    base.reason() + "（用户指定仅本次会话问答）",
                    TRACK_SESSION_ONLY, normMode, false
            );
        }
        if (DOMAIN_NON_AGRI.equals(base.domain())) {
            boolean locked = MODE_USER_OVERLAY.equals(normMode);
            String reason = locked
                    ? base.reason() + "（系统判定非农事内容，已锁定为会话临时态以防污染图谱）"
                    : base.reason();
            return new ClassificationResult(
                    DOMAIN_NON_AGRI, "none", base.confidence(), base.stage(),
                    reason, TRACK_SESSION_ONLY, normMode, locked
            );
        }
        return new ClassificationResult(
                DOMAIN_AGRI,
                (base.cropScope() == null || base.cropScope().isBlank() || "none".equals(base.cropScope()))
                        ? "general_agri" : base.cropScope(),
                base.confidence(), base.stage(), base.reason(),
                TRACK_USER_OVERLAY, normMode, false
        );
    }

    private RuleMatch matchLexicon(String text) {
        Set<String> plumHits = new LinkedHashSet<>();
        Set<String> agriHits = new LinkedHashSet<>();
        if (text != null && !text.isBlank()) {
            for (String t : PLUM_CORE_TERMS) {
                if (text.contains(t)) plumHits.add(t);
            }
            for (String t : AGRI_LEXICON) {
                if (text.contains(t)) agriHits.add(t);
            }
            String lower = text.toLowerCase(Locale.ROOT);
            // Tokenize filename separators (_ - / .) into spaces so e.g. "photo_brown_rot_leaf.png" matches "brown rot" + "leaf" (N5)
            String normalizedEn = lower.replaceAll("[_\\-/\\\\\\.]+", " ");
            for (String t : PLUM_EN_TERMS) {
                if (containsEnglishWordOrPhrase(normalizedEn, t) || containsEnglishWordOrPhrase(lower, t)) {
                    plumHits.add(t);
                }
            }
            for (String t : AGRI_EN_LEXICON) {
                if (containsEnglishWordOrPhrase(normalizedEn, t) || containsEnglishWordOrPhrase(lower, t)) {
                    agriHits.add(t);
                }
            }
        }
        int score = plumHits.size() * 3 + agriHits.size();
        return new RuleMatch(plumHits, agriHits, score);
    }

    private boolean containsEnglishWordOrPhrase(String lowerText, String phrase) {
        int idx = lowerText.indexOf(phrase);
        while (idx >= 0) {
            boolean leftOk = idx == 0 || !Character.isLetterOrDigit(lowerText.charAt(idx - 1));
            int end = idx + phrase.length();
            boolean rightOk = end >= lowerText.length() || !Character.isLetterOrDigit(lowerText.charAt(end));
            if (leftOk && rightOk) return true;
            idx = lowerText.indexOf(phrase, idx + 1);
        }
        return false;
    }

    private ClassificationResult callSemanticClassifier(String title, String head) {
        String key = resolveApiKey();
        if (!openCodeEnabled || key.isBlank()) {
            return null;
        }
        try {
            String userText = "文档名：" + title + "\n内容摘录（前1500字）：\n"
                    + (head.isBlank() ? "(纯图片或扫描件，暂无文本层，请先根据文件名保守判断)" : head);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", classifierModel);
            body.put("thinking", Map.of("type", "disabled"));
            body.put("temperature", 0.0);
            body.put("max_tokens", 160);
            body.put("messages", List.of(
                    Map.of("role", "system", "content", CLASSIFIER_PROMPT),
                    Map.of("role", "user", "content", userText)
            ));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(openCodeUrl))
                    .timeout(Duration.ofMillis(Math.max(1500, timeoutMs)))
                    .header("Authorization", "Bearer " + key)
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "FarMap/1.0")
                    .header("x-opencode-session", "doc-gate-" + UUID.randomUUID())
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().isBlank()) {
                return null;
            }
            JsonNode root = mapper.readTree(resp.body());
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            String cleaned = stripFences(content);
            JsonNode parsed = mapper.readTree(cleaned);

            String domainRaw = parsed.path("domain").asText("NON_AGRI").trim().toUpperCase(Locale.ROOT);
            String domain = DOMAIN_AGRI.equals(domainRaw) ? DOMAIN_AGRI : DOMAIN_NON_AGRI;
            String cropRaw = parsed.path("crop_scope").asText("none").trim().toLowerCase(Locale.ROOT);
            String cropScope = DOMAIN_NON_AGRI.equals(domain) ? "none"
                    : ("plum".equals(cropRaw) ? "plum" : "general_agri");
            double conf = parsed.path("confidence").asDouble(0.8);
            if (!Double.isFinite(conf) || conf < 0.0 || conf > 1.0) conf = 0.8;
            String reason = parsed.path("reason").asText("").trim();
            if (reason.isEmpty()) {
                reason = DOMAIN_AGRI.equals(domain) ? "语义判别为农事相关文档" : "语义判别为非农业文档";
            }
            return new ClassificationResult(
                    domain, cropScope, conf, "LLM_STAGE2", reason,
                    DOMAIN_AGRI.equals(domain) ? TRACK_USER_OVERLAY : TRACK_SESSION_ONLY,
                    MODE_AUTO, false
            );
        } catch (Exception ex) {
            log.debug("Stage-2 semantic domain classifier failed, falling back to rules: {}", ex.getMessage());
            return null;
        }
    }

    public static String normalizeMode(String mode) {
        if (mode == null || mode.isBlank()) return MODE_AUTO;
        String u = mode.trim().toUpperCase(Locale.ROOT);
        if (MODE_SESSION_ONLY.equals(u) || "SESSION".equals(u)) return MODE_SESSION_ONLY;
        if (MODE_USER_OVERLAY.equals(u) || "OVERLAY".equals(u) || "KNOWLEDGE".equals(u)) return MODE_USER_OVERLAY;
        return MODE_AUTO;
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

    private record RuleMatch(Set<String> plumHits, Set<String> agriHits, int totalScore) {
        List<String> previewTerms(int limit) {
            List<String> out = new ArrayList<>();
            for (String s : plumHits) { if (out.size() < limit) out.add(s); }
            for (String s : agriHits) { if (out.size() < limit && !out.contains(s)) out.add(s); }
            return out;
        }
    }

    public record ClassificationResult(
            String domain,
            String cropScope,
            double confidence,
            String stage,
            String reason,
            String track,
            String requestedMode,
            boolean lockedToSessionOnly
    ) {}
}
