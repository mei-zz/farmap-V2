package com.mei.zhgy.service.copilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * Zero-latency asynchronous long-term memory extractor (Stage C1).
 *
 * <p>Consumes ONLY {@code userMessage + serverDate + active farmId/fieldId + activeMemories}
 * (strictly excludes Assistant replies to prevent hallucination feedback loops).
 * Runs a sub-2ms keyword pre-filter before dispatching an async non-thinking call to
 * OpenCode {@code deepseek-v4.1-flash}, validates verbatim {@code evidence_quote} anchoring,
 * blocks pesticide dosage strings, compares against active memories (ADD / UPDATE / NOOP),
 * and persists {@code PENDING} proposals via {@link CopilotMemoryProposalService}.</p>
 */
@Service
public class CopilotAsyncMemoryExtractor {
    private static final Logger log = LoggerFactory.getLogger(CopilotAsyncMemoryExtractor.class);
    private static final ZoneId COPILOT_ZONE = ZoneId.of("Asia/Shanghai");
    private static final String EXTERNAL_USER_AGENT =
            "Mozilla/5.0 (compatible; Google-Agent; +https://developers.google.com/crawling/docs/crawlers-fetchers/google-agent)";

    private static final String[] PREFILTER_KEYWORDS = {
            "认证", "有机", "绿色", "上次施药", "打过", "喷过", "采收", "紫色土", "黄泥土",
            "偏好", "无人机", "低残", "记住", "无公害", "施药", "采摘", "土壤", "飞防", "生物防治", "树龄", "海拔", "灌溉"
    };

    private static final Set<String> ALLOWED_USER_PREF_KEYS = Set.of(
            "preferred_treatment_style", "preferred_spray_equipment", "labor_capacity",
            "preferred_response_detail", "preferred_risk_level",
            "avoid_operation_window", "preferred_operation_window", "avoid_operation_type"
    );

    private static final Pattern DOSAGE_PATTERN = Pattern.compile(
            "(?s).*(\\d+(?:[.．]\\d+)?\\s*(?:倍液|毫升/亩|克/亩|ml/l|g/l|ppm|g/亩|ml/亩)|稀释倍数|配药浓度|配药剂量).*");

    private static final String EXTRACTOR_SYSTEM_PROMPT = """
            你是 FarMap 巫山脆李果园长期记忆提炼器。仅从用户本轮原话（userMessage）中提炼值得长期记住的果园档案或用户偏好，严禁猜测或编造。
            允许的 key 仅限：
            - 果园档案（memoryType=ORCHARD_PROFILE）：quality_certification（果园认证，如绿色食品认证/有机认证）、last_spray_event（上次施药日期与药剂，需解析相对日期到具体 YYYY-MM-DD）、expected_harvest_window（预计采收期）、soil_type（地块土壤类型，如紫色土/黄泥土）、plum_variety、tree_age_years、elevation_band、irrigation_facility、historical_high_risk_pests。
            - 用户偏好（memoryType=USER_PREFERENCE 或 OPERATING_CONSTRAINT，scope=USER）：preferred_treatment_style（LOW_RESIDUE/BIOLOGICAL/LOW_COST）、preferred_spray_equipment（DRONE/BACKPACK_SPRAYER/MIST_BLOWER 等）、labor_capacity、preferred_risk_level（CONSERVATIVE/BALANCED）、avoid_operation_window、preferred_operation_window。
            严禁提炼具体农药配药剂量、稀释倍数或浓度（如 1000倍液、50毫升/亩）。
            每条候选必须包含原话逐字子串 evidence_quote（直接摘自 userMessage，不得改写）。若无可提炼信息，返回 {"items":[]}。
            严格输出 JSON 对象：
            {"items":[{"key":"...","value":"...","scope":"FARM|FIELD|USER","memoryType":"ORCHARD_PROFILE|USER_PREFERENCE|OPERATING_CONSTRAINT","evidence_quote":"用户原话子串"}]}
            """;

    private final CopilotLongTermMemoryService memories;
    private final CopilotMemoryProposalService proposals;
    private final ObjectMapper objectMapper;
    private final RestTemplate restTemplate;
    private final ExecutorService executor;

    @Value("${farmap.ai.opencode.enabled:true}")
    private boolean openCodeEnabled = true;

    @Value("${farmap.ai.opencode.url:https://opencode.ai/inference/go/openai/v1/chat/completions}")
    private String openCodeUrl = "https://opencode.ai/inference/go/openai/v1/chat/completions";

    @Value("${farmap.ai.opencode.model:deepseek-v4.1-flash}")
    private String openCodeModel = "deepseek-v4.1-flash";

    @Value("${farmap.ai.opencode.api-key:}")
    private String openCodeApiKey = "";

    @Autowired
    public CopilotAsyncMemoryExtractor(CopilotLongTermMemoryService memories,
                                       CopilotMemoryProposalService proposals,
                                       ObjectMapper objectMapper) {
        this.memories = memories;
        this.proposals = proposals;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1500);
        factory.setReadTimeout(5000);
        this.restTemplate = new RestTemplate(factory);
        this.executor = Executors.newFixedThreadPool(4, runnable -> {
            Thread t = new Thread(runnable, "farmap-async-memory-extractor");
            t.setDaemon(true);
            return t;
        });
    }

    /** Sub-2ms deterministic keyword pre-filter. */
    public boolean hitsPreFilter(String userMessage) {
        if (userMessage == null || userMessage.isBlank()) return false;
        String lower = userMessage.toLowerCase(Locale.ROOT);
        for (String kw : PREFILTER_KEYWORDS) {
            if (lower.contains(kw)) return true;
        }
        return false;
    }

    /**
     * Asynchronously extracts memory proposals from {@code userMessage} only.
     * Returns immediately with an empty completed future if pre-filter misses.
     */
    public CompletableFuture<List<CopilotMemoryProposalService.ProposalView>> extractAsync(
            Long userId,
            String userMessage,
            LocalDate serverDate,
            CopilotStableContext scope,
            String conversationId,
            String turnId) {
        if (userId == null || proposals == null || !hitsPreFilter(userMessage)) {
            return CompletableFuture.completedFuture(List.of());
        }
        String apiKey = resolveApiKey();
        if (!openCodeEnabled || !StringUtils.hasText(apiKey)) {
            return CompletableFuture.completedFuture(List.of());
        }
        LocalDate effectiveDate = serverDate == null ? LocalDate.now(COPILOT_ZONE) : serverDate;
        CopilotStableContext safeScope = scope == null ? new CopilotStableContext() : scope.copy();
        return CompletableFuture.supplyAsync(() -> {
            try {
                return runExtraction(userId, userMessage, effectiveDate, safeScope, conversationId, turnId, apiKey);
            } catch (Exception ex) {
                log.debug("Async memory extraction skipped/failed: {}", ex.getMessage());
                return List.of();
            }
        }, executor);
    }

    private List<CopilotMemoryProposalService.ProposalView> runExtraction(
            Long userId,
            String userMessage,
            LocalDate serverDate,
            CopilotStableContext scope,
            String conversationId,
            String turnId,
            String apiKey) {
        List<CopilotLongTermMemory> activeMemories = loadActiveMemoriesSafely(userId, scope);
        List<ExtractedItem> items = callExtractorLlm(userMessage, serverDate, scope, activeMemories, apiKey);
        if (items.isEmpty()) {
            return List.of();
        }
        List<CopilotMemoryProposalService.ProposalView> created = new ArrayList<>();
        for (ExtractedItem item : items) {
            CopilotMemoryProposalService.ProposalView view = validateAndPersist(
                    userId, userMessage, serverDate, scope, activeMemories, item, conversationId, turnId);
            if (view != null) {
                created.add(view);
            }
        }
        return created;
    }

    private List<CopilotLongTermMemory> loadActiveMemoriesSafely(Long userId, CopilotStableContext scope) {
        if (memories == null) return List.of();
        try {
            return memories.retrieve(userId, scope, null);
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private List<ExtractedItem> callExtractorLlm(String userMessage,
                                                 LocalDate serverDate,
                                                 CopilotStableContext scope,
                                                 List<CopilotLongTermMemory> activeMemories,
                                                 String apiKey) {
        try {
            Map<String, Object> userPayload = new LinkedHashMap<>();
            userPayload.put("serverDate", serverDate.toString());
            userPayload.put("farmId", scope.getFarmId());
            userPayload.put("fieldId", scope.getFieldId());
            List<Map<String, String>> existingSummary = new ArrayList<>();
            for (CopilotLongTermMemory m : activeMemories) {
                if (existingSummary.size() >= 12) break;
                existingSummary.add(Map.of(
                        "key", m.getKey() == null ? "" : m.getKey(),
                        "value", m.getValue() == null ? "" : m.getValue(),
                        "scope", m.getScope() == null ? "" : m.getScope().name()));
            }
            userPayload.put("existingActiveMemories", existingSummary);
            userPayload.put("userMessage", userMessage);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", openCodeModel);
            body.put("thinking", Map.of("type", "disabled"));
            body.put("temperature", 0.1);
            body.put("max_tokens", 512);
            body.put("messages", List.of(
                    Map.of("role", "system", "content", EXTRACTOR_SYSTEM_PROMPT),
                    Map.of("role", "user", "content", objectMapper.writeValueAsString(userPayload))
            ));

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(apiKey);
            headers.set("User-Agent", EXTERNAL_USER_AGENT);
            headers.set("x-opencode-session", "mem-extract-" + UUID.randomUUID());

            ResponseEntity<String> response = restTemplate.exchange(
                    openCodeUrl, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
            if (!response.getStatusCode().is2xxSuccessful() || !StringUtils.hasText(response.getBody())) {
                return List.of();
            }
            JsonNode root = objectMapper.readTree(response.getBody());
            JsonNode contentNode = root.path("choices").path(0).path("message").path("content");
            if (contentNode.isMissingNode() || contentNode.isNull()) return List.of();
            String rawJson = stripMarkdownFences(contentNode.asText());
            JsonNode parsed = objectMapper.readTree(rawJson);
            JsonNode arr = parsed.isArray() ? parsed : parsed.path("items");
            if (!arr.isArray()) return List.of();

            List<ExtractedItem> results = new ArrayList<>();
            for (JsonNode node : arr) {
                String key = text(node, "key");
                String value = text(node, "value");
                String scopeStr = text(node, "scope");
                String typeStr = text(node, "memoryType");
                String quote = text(node, "evidence_quote");
                if (!StringUtils.hasText(quote)) quote = text(node, "evidenceQuote");
                if (StringUtils.hasText(key) && StringUtils.hasText(value) && StringUtils.hasText(quote)) {
                    results.add(new ExtractedItem(key.trim(), value.trim(), scopeStr, typeStr, quote.trim()));
                }
            }
            return results;
        } catch (Exception ex) {
            log.debug("OpenCode async memory extraction call failed: {}", ex.getMessage());
            return List.of();
        }
    }

    private CopilotMemoryProposalService.ProposalView validateAndPersist(
            Long userId,
            String userMessage,
            LocalDate serverDate,
            CopilotStableContext scope,
            List<CopilotLongTermMemory> activeMemories,
            ExtractedItem item,
            String conversationId,
            String turnId) {
        // 1. Evidence quote anchoring check (must appear verbatim in userMessage after whitespace/punctuation normalization)
        if (!isAnchoredInUserMessage(userMessage, item.evidenceQuote())) {
            log.debug("Rejected unanchored memory candidate key={} quote={}", item.key(), item.evidenceQuote());
            return null;
        }

        // 2. Intercept pesticide dosage / concentration
        String combinedLower = (item.key() + " " + item.value() + " " + item.evidenceQuote()).toLowerCase(Locale.ROOT);
        if (DOSAGE_PATTERN.matcher(combinedLower).matches()) {
            log.debug("Intercepted pesticide dosage memory candidate key={}", item.key());
            return null;
        }

        // 3. Resolve canonical key, memoryType, and scope
        CopilotMemoryProposalService.OrchardProfileKey profileKey =
                CopilotMemoryProposalService.OrchardProfileKey.fromMemoryKeyOrAlias(item.key());
        CopilotMemoryType memoryType;
        CopilotMemoryScope targetScope;
        String canonicalKey;
        String lookupMemoryKey;

        if (profileKey != null) {
            CopilotMemoryProposalService.OrchardProfileKey canon = profileKey.canonical();
            canonicalKey = canon.name();
            lookupMemoryKey = canon.memoryKey();
            memoryType = CopilotMemoryType.ORCHARD_PROFILE;
            if ("FIELD".equalsIgnoreCase(item.scope()) && StringUtils.hasText(scope.getFieldId())) {
                targetScope = CopilotMemoryScope.FIELD;
            } else if (StringUtils.hasText(scope.getFarmId())) {
                targetScope = CopilotMemoryScope.FARM;
            } else {
                targetScope = CopilotMemoryScope.USER;
                memoryType = CopilotMemoryType.USER_PREFERENCE;
            }
        } else {
            String normalizedKey = item.key().trim().toLowerCase(Locale.ROOT);
            if (!ALLOWED_USER_PREF_KEYS.contains(normalizedKey)) {
                return null;
            }
            canonicalKey = normalizedKey;
            lookupMemoryKey = normalizedKey;
            targetScope = CopilotMemoryScope.USER;
            memoryType = "OPERATING_CONSTRAINT".equalsIgnoreCase(item.memoryType())
                    ? CopilotMemoryType.OPERATING_CONSTRAINT : CopilotMemoryType.USER_PREFERENCE;
        }

        // 4. Compare against existing ACTIVE memories -> ADD / UPDATE / NOOP
        CopilotLongTermMemory existing = findMatchingActive(activeMemories, targetScope, scope, lookupMemoryKey, canonicalKey);
        String proposalAction = CopilotMemoryProposalService.ACTION_ADD;
        String existingValue = null;
        if (existing != null) {
            if (isEquivalentValue(existing.getValue(), item.value())) {
                return null; // NOOP deduplication
            }
            proposalAction = CopilotMemoryProposalService.ACTION_UPDATE;
            existingValue = existing.getValue();
        }

        // 5. Compute expiration & persist PENDING proposal
        Instant expiresAt = CopilotMemoryProposalService.computeDefaultExpiresAt(
                profileKey != null ? profileKey.canonical().wireKey() : canonicalKey,
                item.value(), serverDate);
        try {
            return proposals.proposeExtracted(
                    userId,
                    targetScope,
                    targetScope == CopilotMemoryScope.USER ? null : scope.getFarmId(),
                    targetScope == CopilotMemoryScope.FIELD ? scope.getFieldId() : null,
                    memoryType,
                    canonicalKey,
                    item.value(),
                    proposalAction,
                    existingValue,
                    item.evidenceQuote(),
                    expiresAt,
                    conversationId,
                    turnId);
        } catch (RuntimeException ex) {
            log.debug("Failed to persist extracted memory proposal key={}: {}", canonicalKey, ex.getMessage());
            return null;
        }
    }

    private CopilotLongTermMemory findMatchingActive(List<CopilotLongTermMemory> activeMemories,
                                                     CopilotMemoryScope targetScope,
                                                     CopilotStableContext scope,
                                                     String lookupMemoryKey,
                                                     String canonicalKey) {
        if (activeMemories == null || activeMemories.isEmpty()) return null;
        String targetScopeId = targetScope == CopilotMemoryScope.FIELD ? scope.getFieldId()
                : targetScope == CopilotMemoryScope.FARM ? scope.getFarmId() : null;
        for (CopilotLongTermMemory m : activeMemories) {
            if (m.getScope() != targetScope) continue;
            if (!java.util.Objects.equals(m.getScopeId(), targetScopeId)) continue;
            String mk = m.getKey() == null ? "" : m.getKey();
            if (mk.equalsIgnoreCase(lookupMemoryKey) || mk.equalsIgnoreCase(canonicalKey)) {
                return m;
            }
        }
        return null;
    }

    static boolean isAnchoredInUserMessage(String userMessage, String evidenceQuote) {
        if (!StringUtils.hasText(userMessage) || !StringUtils.hasText(evidenceQuote)) return false;
        String compactMsg = CopilotQueryNormalizer.compactForMatching(userMessage);
        String compactQuote = CopilotQueryNormalizer.compactForMatching(evidenceQuote);
        return compactQuote.length() >= 2 && compactMsg.contains(compactQuote);
    }

    private boolean isEquivalentValue(String a, String b) {
        if (a == null || b == null) return false;
        return CopilotQueryNormalizer.compactForMatching(a)
                .equals(CopilotQueryNormalizer.compactForMatching(b));
    }

    private String resolveApiKey() {
        String envKey = System.getenv("FARMAP_OPENCODE_API_KEY");
        if (StringUtils.hasText(envKey)) return envKey.trim();
        return openCodeApiKey == null ? "" : openCodeApiKey.trim();
    }

    private String stripMarkdownFences(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline > 0) trimmed = trimmed.substring(firstNewline + 1);
            if (trimmed.endsWith("```")) trimmed = trimmed.substring(0, trimmed.length() - 3);
        }
        return trimmed.trim();
    }

    private String text(JsonNode node, String field) {
        JsonNode child = node.path(field);
        return child.isMissingNode() || child.isNull() ? null : child.asText();
    }

    private record ExtractedItem(String key, String value, String scope, String memoryType, String evidenceQuote) {}
}
