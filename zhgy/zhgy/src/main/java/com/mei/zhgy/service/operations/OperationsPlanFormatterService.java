package com.mei.zhgy.service.operations;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mei.zhgy.service.field.FarmField;
import com.mei.zhgy.service.field.FarmFieldService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Structures colloquial user text or voice dictation into a clean, uniform FarMap
 * calendar plan draft for user review and confirmation before saving.
 */
@Service
public class OperationsPlanFormatterService {
    private static final Logger log = LoggerFactory.getLogger(OperationsPlanFormatterService.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final String EXTERNAL_USER_AGENT = "FarMap-Plan-Formatter/2.0";

    private static final Pattern CN_TIME = Pattern.compile("(?:早上|上午|清晨|早晨|中午|下午|傍晚|晚上)?\\s*(\\d{1,2}|[零一二两三四五六七八九十]{1,3})\\s*(?:点|时|:|：)\\s*(半|(\\d{1,2}|[零一二三四五六七八九十]{1,3})\\s*分?)?");
    private static final Pattern ISO_DATE = Pattern.compile("(20\\d{2})[-/.年](\\d{1,2})[-/.月](\\d{1,2})日?");
    private static final Pattern MONTH_DAY = Pattern.compile("(\\d{1,2})\\s*月\\s*(\\d{1,2})\\s*[日号]?");

    private static final String SYSTEM_PROMPT = """
            你是 FarMap 智慧果园农事计划排版助手。用户会输入一段大白话、较长叙述或语音转写文字，请你将其整理成格式统一、规范简洁的农事计划草稿，供用户确认后写入农事日历。
            严格要求：
            1. title（规范短标题）：必须控制在 6~16 个汉字以内，格式与“石硫合剂清园喷施”、“三沟排水疏通”、“树干涂白防冻”、“L-01 冬季清园”一致；去除“明天记得、帮我、叫老张、麻烦、一下”等口语废话，不要加书名号或句号。
            2. fieldId：严格从候选地块列表中匹配最相关的 fieldId；如果用户未提及具体地块，使用默认地块或候选列表第 1 个地块。
            3. scheduledFor：解析为 YYYY-MM-DD（参考当前北京时间与用户点击的默认日期；如未提及日期，使用默认日期）。
            4. remindAt：格式为 YYYY-MM-DD HH:mm。如果用户明确说了几点提醒（例如“七点半提醒”“下午两点半”），按其时间设置；如果用户没有主动提及提醒时间，必须默认设为计划当天的 08:00（即 "{scheduledFor} 08:00"）。
            5. priority：紧急/病虫爆发/防冻抢收用 HIGH，常规清园/修剪/施肥/疏沟用 MEDIUM，观察巡查/预防备忘用 LOW。
            6. detail（规范作业说明）：将用户原意整理为清晰、条理化的 2~4 条简洁要点（每条以“- ”开头，保留全部关键信息如人员、药剂、检查项、注意事项，绝不编造未提及的农药剂量）。
            7. summaryNote：用一句话简短说明本次 AI 整理结果（25字以内）。
            只输出严格 JSON 对象，不要附加 markdown 代码块或额外解释：
            {"title":"...","fieldId":"...","scheduledFor":"YYYY-MM-DD","remindAt":"YYYY-MM-DD HH:mm","remindEnabled":true,"priority":"HIGH|MEDIUM|LOW","detail":"- 要点1\\n- 要点2","summaryNote":"..."}
            """;

    private final FarmFieldService farmFieldService;
    private final ObjectMapper objectMapper;
    private final RestTemplate restTemplate;

    @Value("${farmap.ai.opencode.enabled:true}")
    private boolean openCodeEnabled = true;

    @Value("${farmap.ai.opencode.url:https://opencode.ai/inference/go/openai/v1/chat/completions}")
    private String openCodeUrl = "https://opencode.ai/inference/go/openai/v1/chat/completions";

    @Value("${farmap.ai.opencode.model:deepseek-v4.1-flash}")
    private String openCodeModel = "deepseek-v4.1-flash";

    @Value("${farmap.ai.opencode.api-key:}")
    private String openCodeApiKey = "";

    @Value("${farmap.ai.bailian.api-key:${BAILIAN_API_KEY:}}")
    private String bailianApiKey = "";

    @Value("${farmap.ai.bailian.base-url:${BAILIAN_API_BASE_URL:https://dashscope.aliyuncs.com/compatible-mode/v1}}")
    private String bailianBaseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";

    @Value("${farmap.ai.bailian.model:qwen-plus}")
    private String bailianModel = "qwen-plus";

    @Autowired
    public OperationsPlanFormatterService(FarmFieldService farmFieldService, ObjectMapper objectMapper) {
        this.farmFieldService = farmFieldService;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(4000);
        factory.setReadTimeout(12000);
        this.restTemplate = new RestTemplate(factory);
    }

    public Map<String, Object> formatDraft(Integer farmId, String rawText, String defaultDate, String defaultFieldId, Long actorId) {
        String text = rawText == null ? "" : rawText.trim();
        if (text.isEmpty()) {
            throw OperationsWriteException.validation(null, "请输入计划内容或语音转写文本");
        }
        if (text.length() > 2000) {
            text = text.substring(0, 2000);
        }

        LocalDate today = LocalDate.now(SHANGHAI);
        LocalDate fallbackDate = parseIsoDate(defaultDate);
        if (fallbackDate == null) fallbackDate = today;

        List<FarmField> fields = loadAuthorizedFields(farmId, actorId);
        FarmField fallbackField = resolveFallbackField(fields, defaultFieldId);

        Map<String, Object> aiDraft = tryLlmFormat(text, today, fallbackDate, fields, fallbackField);
        boolean usedAi = aiDraft != null;
        Map<String, Object> draft = usedAi ? aiDraft : fallbackFormat(text, today, fallbackDate, fields, fallbackField);

        // Normalize and enforce uniform guarantees (default 08:00 reminder, valid fieldId, bounded title)
        String scheduledFor = parseIsoDate(string(draft.get("scheduledFor"))) != null
                ? parseIsoDate(string(draft.get("scheduledFor"))).toString()
                : fallbackDate.toString();
        boolean remindEnabled = draft.get("remindEnabled") == null || Boolean.parseBoolean(String.valueOf(draft.get("remindEnabled")));
        String remindAt = normalizeRemindAt(scheduledFor, string(draft.get("remindAt")), remindEnabled);

        FarmField matchedField = resolveField(fields, string(draft.get("fieldId")), text, fallbackField);
        String title = sanitizeTitle(string(draft.get("title")), text);
        String detail = sanitizeDetail(string(draft.get("detail")), text);
        String priority = normalizePriority(string(draft.get("priority")), text);
        String summaryNote = string(draft.get("summaryNote"));
        if (!StringUtils.hasText(summaryNote)) {
            summaryNote = usedAi
                    ? "已按日历统一格式整理排版，默认 " + remindAt.substring(11) + " 提醒，确认后生效。"
                    : "已自动提炼规范标题与作业要点，默认 " + remindAt.substring(11) + " 提醒，确认后生效。";
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("title", title);
        result.put("fieldId", matchedField == null ? defaultFieldId : matchedField.getFieldId());
        result.put("fieldName", matchedField == null ? null : matchedField.getName());
        result.put("scheduledFor", scheduledFor);
        result.put("remindAt", remindAt);
        result.put("remindEnabled", remindEnabled);
        result.put("priority", priority);
        result.put("detail", detail);
        result.put("originalText", text);
        result.put("summaryNote", summaryNote);
        result.put("formattedBy", usedAi ? "LLM" : "RULE_FALLBACK");
        return result;
    }

    private Map<String, Object> tryLlmFormat(String rawText, LocalDate today, LocalDate defaultDate,
                                             List<FarmField> fields, FarmField defaultField) {
        String url;
        String apiKey;
        String model;
        boolean useOpenCode = openCodeEnabled && StringUtils.hasText(resolveOpenCodeKey());
        if (useOpenCode) {
            url = openCodeUrl;
            apiKey = resolveOpenCodeKey();
            model = openCodeModel;
        } else if (StringUtils.hasText(resolveBailianKey())) {
            String base = bailianBaseUrl.replaceAll("/+$", "");
            url = base.endsWith("/chat/completions") ? base : base + "/chat/completions";
            apiKey = resolveBailianKey();
            model = bailianModel;
        } else {
            return null;
        }

        try {
            StringBuilder fieldList = new StringBuilder();
            for (FarmField f : fields) {
                if (fieldList.length() > 0) fieldList.append("；");
                fieldList.append(f.getFieldId()).append("(").append(f.getName()).append(")");
            }
            String userPrompt = "当前北京时间日期：" + today + "（" + weekdayCn(today.getDayOfWeek()) + "）\n"
                    + "用户点击的默认计划日期：" + defaultDate + "\n"
                    + "默认地块：" + (defaultField == null ? "无" : defaultField.getFieldId() + "(" + defaultField.getName() + ")") + "\n"
                    + "可选授权地块：" + (fieldList.length() == 0 ? "无" : fieldList) + "\n"
                    + "用户原始输入：" + rawText;

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("temperature", 0.1);
            body.put("max_tokens", 500);
            if (useOpenCode) {
                body.put("thinking", Map.of("type", "disabled"));
            }
            body.put("messages", List.of(
                    Map.of("role", "system", "content", SYSTEM_PROMPT),
                    Map.of("role", "user", "content", userPrompt)
            ));

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(apiKey);
            headers.set("User-Agent", EXTERNAL_USER_AGENT);
            if (useOpenCode) {
                headers.set("x-opencode-session", "farmap-plan-fmt-" + java.util.UUID.randomUUID());
            }

            ResponseEntity<String> resp = restTemplate.exchange(url, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
            if (!resp.getStatusCode().is2xxSuccessful() || !StringUtils.hasText(resp.getBody())) return null;
            JsonNode root = objectMapper.readTree(resp.getBody());
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            if (!StringUtils.hasText(content)) return null;
            String cleaned = stripFences(content);
            JsonNode node = objectMapper.readTree(cleaned);
            if (!node.isObject()) return null;

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("title", node.path("title").asText(""));
            out.put("fieldId", node.path("fieldId").asText(""));
            out.put("scheduledFor", node.path("scheduledFor").asText(""));
            out.put("remindAt", node.path("remindAt").asText(""));
            if (node.has("remindEnabled") && node.get("remindEnabled").isBoolean()) {
                out.put("remindEnabled", node.get("remindEnabled").booleanValue());
            }
            out.put("priority", node.path("priority").asText(""));
            out.put("detail", node.path("detail").asText(""));
            out.put("summaryNote", node.path("summaryNote").asText(""));
            return out;
        } catch (Exception ex) {
            log.warn("Operations plan LLM formatting failed, falling back to deterministic formatter: {}", ex.getMessage());
            return null;
        }
    }

    private Map<String, Object> fallbackFormat(String text, LocalDate today, LocalDate defaultDate,
                                               List<FarmField> fields, FarmField defaultField) {
        LocalDate date = inferDate(text, today, defaultDate);
        LocalTime time = inferTime(text);
        String remindAt = date + " " + (time == null ? "08:00" : time.format(TIME_FMT));
        FarmField field = resolveField(fields, null, text, defaultField);

        String title = text
                .replaceAll("^(?:明天|后天|大后天|今天|下周[一二三四五六日天]|这周[一二三四五六日天]|\\d{1,2}月\\d{1,2}[日号]?)\\s*", "")
                .replaceAll("(?:早上|上午|下午|晚上|中午|清晨)?\\s*\\d{1,2}(?:点半|点\\d{0,2}分?|:\\d{2})\\s*(?:提醒我|提醒)?", "")
                .replaceAll("(?:帮我|记得|麻烦|安排|计划|一下|别忘了|最好)", "")
                .replaceAll("[，。！？；,;\\s]+", " ")
                .trim();
        if (title.length() > 16) title = title.substring(0, 16).trim();
        if (title.isBlank()) title = "农事作业计划";

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("title", title);
        out.put("fieldId", field == null ? null : field.getFieldId());
        out.put("scheduledFor", date.toString());
        out.put("remindAt", remindAt);
        out.put("remindEnabled", true);
        out.put("priority", normalizePriority(null, text));
        out.put("detail", "- 作业内容：" + text + "\n- 提醒时间：" + remindAt);
        return out;
    }

    private List<FarmField> loadAuthorizedFields(Integer farmId, Long actorId) {
        if (farmFieldService == null || farmId == null || actorId == null) return List.of();
        try {
            List<FarmField> list = farmFieldService.list(farmId, actorId);
            return list == null ? List.of() : list;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private FarmField resolveFallbackField(List<FarmField> fields, String defaultFieldId) {
        if (fields.isEmpty()) return null;
        if (StringUtils.hasText(defaultFieldId)) {
            for (FarmField f : fields) {
                if (defaultFieldId.equalsIgnoreCase(f.getFieldId())) return f;
            }
        }
        return fields.get(0);
    }

    private FarmField resolveField(List<FarmField> fields, String candidateId, String rawText, FarmField fallback) {
        if (fields.isEmpty()) return null;
        if (StringUtils.hasText(candidateId)) {
            for (FarmField f : fields) {
                if (candidateId.trim().equalsIgnoreCase(f.getFieldId())
                        || (f.getName() != null && f.getName().equalsIgnoreCase(candidateId.trim()))) {
                    return f;
                }
            }
        }
        String hay = rawText == null ? "" : rawText.toLowerCase(Locale.ROOT);
        for (FarmField f : fields) {
            if (f.getFieldId() != null && hay.contains(f.getFieldId().toLowerCase(Locale.ROOT))) return f;
            if (f.getName() != null) {
                String name = f.getName().toLowerCase(Locale.ROOT);
                if (hay.contains(name)) return f;
                // Match short code like L-01 / L-02 inside field name
                Matcher m = Pattern.compile("([a-z]-\\d{2})", Pattern.CASE_INSENSITIVE).matcher(f.getName());
                if (m.find() && hay.contains(m.group(1).toLowerCase(Locale.ROOT))) return f;
            }
        }
        return fallback;
    }

    private LocalDate inferDate(String text, LocalDate today, LocalDate defaultDate) {
        Matcher iso = ISO_DATE.matcher(text);
        if (iso.find()) {
            try {
                return LocalDate.of(Integer.parseInt(iso.group(1)), Integer.parseInt(iso.group(2)), Integer.parseInt(iso.group(3)));
            } catch (Exception ignored) {}
        }
        Matcher md = MONTH_DAY.matcher(text);
        if (md.find()) {
            try {
                LocalDate candidate = LocalDate.of(today.getYear(), Integer.parseInt(md.group(1)), Integer.parseInt(md.group(2)));
                return candidate.isBefore(today.minusMonths(6)) ? candidate.plusYears(1) : candidate;
            } catch (Exception ignored) {}
        }
        if (text.contains("大后天")) return today.plusDays(3);
        if (text.contains("后天")) return today.plusDays(2);
        if (text.contains("明天")) return today.plusDays(1);
        if (text.contains("今天")) return today;
        return defaultDate;
    }

    private LocalTime inferTime(String text) {
        Matcher m = CN_TIME.matcher(text);
        if (!m.find()) return null;
        int hour = parseCnNumber(m.group(1));
        if (hour < 0 || hour > 23) return null;
        String full = m.group(0);
        if ((full.contains("下午") || full.contains("晚上") || full.contains("傍晚")) && hour < 12) {
            hour += 12;
        }
        int minute = 0;
        String minPart = m.group(2);
        if ("半".equals(minPart)) minute = 30;
        else if (m.group(3) != null) {
            int parsed = parseCnNumber(m.group(3));
            if (parsed >= 0 && parsed <= 59) minute = parsed;
        }
        return LocalTime.of(hour, minute);
    }

    private int parseCnNumber(String token) {
        if (token == null) return -1;
        String s = token.trim();
        if (s.matches("\\d{1,2}")) return Integer.parseInt(s);
        return switch (s) {
            case "零" -> 0; case "一" -> 1; case "二", "两" -> 2; case "三" -> 3; case "四" -> 4;
            case "五" -> 5; case "六" -> 6; case "七" -> 7; case "八" -> 8; case "九" -> 9;
            case "十" -> 10; case "十一" -> 11; case "十二" -> 12; case "十五" -> 15; case "二十" -> 20;
            case "三十" -> 30; case "四十" -> 40; case "四十五" -> 45;
            default -> -1;
        };
    }

    public static String normalizeRemindAt(String scheduledFor, String rawRemindAt, boolean remindEnabled) {
        if (!remindEnabled) return null;
        if (StringUtils.hasText(rawRemindAt)) {
            String trimmed = rawRemindAt.trim().replace('T', ' ');
            if (trimmed.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}(:\\d{2})?")) {
                return trimmed.substring(0, 16);
            }
            if (trimmed.matches("\\d{2}:\\d{2}") && StringUtils.hasText(scheduledFor)) {
                return scheduledFor.trim() + " " + trimmed;
            }
        }
        return StringUtils.hasText(scheduledFor) ? scheduledFor.trim() + " 08:00" : null;
    }

    private LocalDate parseIsoDate(String value) {
        if (!StringUtils.hasText(value)) return null;
        try { return LocalDate.parse(value.trim().substring(0, Math.min(10, value.trim().length()))); }
        catch (Exception ignored) { return null; }
    }

    private String sanitizeTitle(String candidate, String fallback) {
        String s = StringUtils.hasText(candidate) ? candidate.trim() : (fallback == null ? "农事计划" : fallback.trim());
        s = s.replaceAll("[\\r\\n]+", " ").replaceAll("[《》\"“”]", "").replaceAll("[。！!]$", "").trim();
        if (s.length() > 32) s = s.substring(0, 32).trim();
        return s.isEmpty() ? "农事作业计划" : s;
    }

    private String sanitizeDetail(String candidate, String rawText) {
        String s = StringUtils.hasText(candidate) ? candidate.trim() : "- " + rawText;
        return s.length() > 1500 ? s.substring(0, 1500) : s;
    }

    private String normalizePriority(String candidate, String rawText) {
        if (StringUtils.hasText(candidate)) {
            String u = candidate.trim().toUpperCase(Locale.ROOT);
            if (List.of("HIGH", "MEDIUM", "LOW").contains(u)) return u;
            if ("URGENT".equals(u)) return "HIGH";
            if ("ROUTINE".equals(u)) return "MEDIUM";
            if ("PREVENTIVE".equals(u)) return "LOW";
        }
        if (rawText != null && (rawText.contains("紧急") || rawText.contains("马上") || rawText.contains("病虫") || rawText.contains("防冻") || rawText.contains("抢"))) {
            return "HIGH";
        }
        return "MEDIUM";
    }

    private String resolveOpenCodeKey() {
        if (StringUtils.hasText(openCodeApiKey)) return openCodeApiKey.trim();
        String env = System.getenv("FARMAP_OPENCODE_API_KEY");
        if (StringUtils.hasText(env)) return env.trim();
        env = System.getenv("opencode_apikey");
        return StringUtils.hasText(env) ? env.trim() : "";
    }

    private String resolveBailianKey() {
        if (StringUtils.hasText(bailianApiKey)) return bailianApiKey.trim();
        String env = System.getenv("BAILIAN_API_KEY");
        return StringUtils.hasText(env) ? env.trim() : "";
    }

    private String stripFences(String raw) {
        String trimmed = raw.trim();
        if (trimmed.startsWith("```")) {
            trimmed = trimmed.replaceFirst("^```[a-zA-Z]*\\s*", "").replaceFirst("\\s*```$", "").trim();
        }
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        return (start >= 0 && end > start) ? trimmed.substring(start, end + 1) : trimmed;
    }

    private String string(Object v) { return v == null ? null : String.valueOf(v); }

    private String weekdayCn(DayOfWeek dow) {
        return switch (dow) {
            case MONDAY -> "周一"; case TUESDAY -> "周二"; case WEDNESDAY -> "周三"; case THURSDAY -> "周四";
            case FRIDAY -> "周五"; case SATURDAY -> "周六"; case SUNDAY -> "周日";
        };
    }
}
