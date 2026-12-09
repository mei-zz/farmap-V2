package com.mei.zhgy.service.copilot;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Async Semantic Rolling Summary Compactor (P0 #4):
 * Replaces the old static `{"confirmedFacts":["server_validated_context"]}` stub with
 * incremental structured fact compaction whenever visible history exceeds the token threshold
 * (default 20,000 tokens) or every N effective Q&A turns (default 8 turns).
 *
 * Uses cloud `deepseek-v4.1-flash` (thinking: disabled) when configured, with a deterministic
 * offline extractor fallback so real orchard facts, constraints, decided actions, and referenced
 * documents are always preserved even without external LLM credentials.
 */
@Service
public class CopilotRollingSummaryService {
    private static final Logger log = LoggerFactory.getLogger(CopilotRollingSummaryService.class);
    public static final int SCHEMA_VERSION = 2;

    private static final String SUMMARY_SYSTEM_PROMPT = """
            你是 FarMap 农事助手的「长对话滚动摘要压缩器」。
            请将「已有结构化摘要」与「新增历史对话」合并压缩为单个紧凑 JSON 对象（严禁输出 markdown 代码块或额外解释）：
            {
              "orchardProfile": { "area": "", "slope": "", "crop": "", "soil": "", "waterSource": "", "harvestWindow": "" },
              "constraints": ["明确提及的硬约束：如采前安全间隔期PHI、禁限用农药、水源保护区禁用高毒药、有机认证、避雨/避中午打药偏好等"],
              "decidedActions": ["已确认或推荐执行的农事方案与用药/水肥决策"],
              "referencedDocs": ["对话中提及或引用的个人文档/指南名称"],
              "openQuestions": ["仅收录尚未得到助手回答、或明确待用户补充核验的悬而未决事项；已回答完的历史问题严禁放入"],
              "keyFacts": ["其他需要跨轮记住的关键数字、病虫症状、日期或地块结论"]
            }
            规则：
            1) 只保留对话中真实出现过的事实，绝不编造面积、剂量或日期。
            2) 保留并去重已有摘要中的有效事实；若新对话更新了旧事实，以新事实为准。
            3) 严禁将已经答复完成的历史提问放入 openQuestions，避免干扰后续新轮次主题。
            4) 每个数组最多 10 条，每条不超过 80 字，空字段省略或置空字符串。
            """;

    private static final Pattern DOC_TITLE_PATTERN = Pattern.compile("(?:《([^》]{2,60})》|([A-Za-z0-9_\\-\\.\\u4e00-\\u9fa5]{3,60}\\.(?:pdf|docx|pptx|md|txt)))");
    private static final Pattern AREA_PATTERN = Pattern.compile("(\\d+(?:\\.\\d+)?\\s*(?:亩|公顷|株|棵))");
    private static final Pattern SLOPE_PATTERN = Pattern.compile("(坡度[^，。；\\n]{1,16}|[东南西北]坡|山地|缓坡|陡坡|海拔\\s*\\d+\\s*(?:米|m))");
    private static final Pattern PHI_OR_HARVEST_PATTERN = Pattern.compile("((?:安全间隔期|PHI|采收期?|采摘期?|转色期?)[^，。；\\n]{1,28})");
    private static final Pattern CONSTRAINT_PATTERN = Pattern.compile("((?:水源|鱼塘|有机认证|绿色食品|禁止|严禁|不能|避开|切勿|石硫合剂|伤蜂)[^，。；\\n]{2,36})");

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final ExecutorService executor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "farmap-rolling-summary");
        t.setDaemon(true);
        return t;
    });

    @Value("${farmap.copilot.memory.rolling-summary-threshold-tokens:${FARMAP_COPILOT_ROLLING_SUMMARY_THRESHOLD_TOKENS:20000}}")
    private int tokenThreshold = 20_000;

    @Value("${farmap.copilot.memory.rolling-summary-turn-interval:${FARMAP_COPILOT_ROLLING_SUMMARY_TURN_INTERVAL:8}}")
    private int turnInterval = 8;

    @Value("${farmap.ai.opencode.url:https://opencode.ai/inference/go/openai/v1/chat/completions}")
    private String openCodeUrl = "https://opencode.ai/inference/go/openai/v1/chat/completions";

    @Value("${farmap.ai.opencode.api-key:}")
    private String openCodeApiKey = "";

    @Value("${farmap.ai.opencode.model:deepseek-v4.1-flash}")
    private String summaryModel = "deepseek-v4.1-flash";

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    /** Schedules asynchronous rolling summary compaction without blocking user chat latency. */
    public void maybeSummarizeAsync(String conversationId, Long userId, CopilotConversationRepository repository) {
        if (conversationId == null || conversationId.isBlank() || userId == null || repository == null) return;
        if (!inFlight.add(conversationId)) return;
        try {
            executor.submit(() -> {
                try {
                    summarizeIfNeeded(conversationId, userId, repository, false);
                } catch (Exception ex) {
                    log.debug("Async rolling summary skipped for {}: {}", conversationId, ex.getMessage());
                } finally {
                    inFlight.remove(conversationId);
                }
            });
        } catch (RejectedExecutionException ignored) {
            inFlight.remove(conversationId);
        }
    }

    /**
     * Evaluates trigger thresholds (visible tokens >= 20,000 OR effective rounds delta >= 8)
     * and persists a structured semantic rolling summary into `copilot_conversations.summary_json`.
     */
    public boolean summarizeIfNeeded(String conversationId, Long userId, CopilotConversationRepository repository, boolean force) {
        if (conversationId == null || userId == null || repository == null) return false;
        Optional<CopilotConversationSnapshot> opt = repository.find(conversationId, userId);
        if (opt.isEmpty()) return false;
        CopilotConversationSnapshot snapshot = opt.get();

        List<CopilotConversationTurn> allVisible = repository.allTurns(conversationId, userId).stream()
                .filter(CopilotConversationTurnPolicy::isVisibleConversationTurn)
                .toList();
        if (allVisible.isEmpty()) return false;

        int userCount = (int) allVisible.stream().filter(t -> "USER".equalsIgnoreCase(t.getRole())).count();
        int effectiveRounds = Math.max(userCount, Math.max(1, allVisible.size() / 2));
        int totalVisibleTokens = CopilotContextAssembler.estimateVisibleTokens(allVisible);

        Map<String, Object> existing = parseExistingSummary(snapshot.getSummary());
        int lastSummarizedRound = intVal(existing.get("summarizedThroughTurn"), 0);

        int tokenCompactionMinDelta = Math.max(2, Math.min(4, turnInterval));
        boolean tokenTriggered = totalVisibleTokens >= Math.max(1000, tokenThreshold)
                && (lastSummarizedRound == 0 || (effectiveRounds - lastSummarizedRound) >= tokenCompactionMinDelta);
        boolean intervalTriggered = effectiveRounds >= Math.max(2, turnInterval)
                && (effectiveRounds - lastSummarizedRound) >= Math.max(2, turnInterval);
        if (!force && !tokenTriggered && !intervalTriggered) {
            return false;
        }

        // Compact strictly settled older turns (exclude the last 2 Q&A rounds when > 6 visible messages)
        // so the immediate prior turn is never duplicated as a pseudo-prompt inside conversationSummary (P1 #3).
        boolean hasNewerTurnsAfterCompact = !force && allVisible.size() > 6;
        List<CopilotConversationTurn> turnsToCompact = hasNewerTurnsAfterCompact
                ? allVisible.subList(0, allVisible.size() - 4)
                : allVisible;
        Map<String, Object> compacted = compactWithModelOrFallback(
                existing, turnsToCompact, effectiveRounds, totalVisibleTokens, hasNewerTurnsAfterCompact);
        if (compacted == null || compacted.isEmpty()) return false;

        try {
            String json = mapper.writeValueAsString(compacted);
            return repository.updateSummary(conversationId, userId, json);
        } catch (Exception ex) {
            log.debug("Failed to persist rolling summary for {}: {}", conversationId, ex.getMessage());
            return false;
        }
    }

    private Map<String, Object> compactWithModelOrFallback(Map<String, Object> existing,
                                                           List<CopilotConversationTurn> visibleTurns,
                                                           int effectiveRounds,
                                                           int totalVisibleTokens,
                                                           boolean hasNewerTurnsAfterCompact) {
        String apiKey = resolveApiKey();
        if (!apiKey.isBlank()) {
            try {
                Map<String, Object> llmResult = callSummaryModel(existing, visibleTurns, apiKey);
                if (llmResult != null && !llmResult.isEmpty()) {
                    return normalizeSummaryMap(existing, llmResult, effectiveRounds, totalVisibleTokens,
                            "llm:" + summaryModel, hasNewerTurnsAfterCompact);
                }
            } catch (Exception ex) {
                log.debug("Rolling summary LLM fallback triggered: {}", ex.getMessage());
            }
        }
        Map<String, Object> deterministic = buildDeterministicSummary(existing, visibleTurns, hasNewerTurnsAfterCompact);
        return normalizeSummaryMap(existing, deterministic, effectiveRounds, totalVisibleTokens,
                "deterministic", hasNewerTurnsAfterCompact);
    }

    private Map<String, Object> callSummaryModel(Map<String, Object> existing,
                                                 List<CopilotConversationTurn> visibleTurns,
                                                 String apiKey) throws Exception {
        StringBuilder transcript = new StringBuilder();
        // Feed up to ~12,000 chars of historical turns for compact summarization
        int start = Math.max(0, visibleTurns.size() - 32);
        for (int i = start; i < visibleTurns.size(); i++) {
            CopilotConversationTurn t = visibleTurns.get(i);
            String msg = t.getMessage() == null ? "" : t.getMessage().replaceAll("\\s+", " ").trim();
            if (msg.length() > 450) msg = msg.substring(0, 450) + "…";
            transcript.append(t.getRole()).append(": ").append(msg).append('\n');
            if (transcript.length() > 12_000) break;
        }
        String userPrompt = "已有摘要JSON：\n" + mapper.writeValueAsString(existing)
                + "\n\n近期对话记录：\n" + transcript;

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", summaryModel);
        body.put("temperature", 0.1);
        body.put("max_tokens", 1200);
        body.put("thinking", Map.of("type", "disabled"));
        body.put("response_format", Map.of("type", "json_object"));
        body.put("messages", List.of(
                Map.of("role", "system", "content", SUMMARY_SYSTEM_PROMPT),
                Map.of("role", "user", "content", userPrompt)
        ));

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(openCodeUrl))
                .timeout(Duration.ofSeconds(18))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .header("User-Agent", "FarMap/1.0")
                .header("x-opencode-session", "rolling-summary-" + UUID.randomUUID())
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();

        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200 || resp.body() == null) return null;
        JsonNode root = mapper.readTree(resp.body());
        String content = root.path("choices").path(0).path("message").path("content").asText("").trim();
        if (content.isBlank()) return null;
        int s = content.indexOf('{');
        int e = content.lastIndexOf('}');
        if (s >= 0 && e > s) content = content.substring(s, e + 1);
        return mapper.readValue(content, new TypeReference<>() {});
    }

    /** Deterministic structured extractor when offline or LLM unavailable (never returns empty stub). */
    Map<String, Object> buildDeterministicSummary(Map<String, Object> existing, List<CopilotConversationTurn> visibleTurns) {
        return buildDeterministicSummary(existing, visibleTurns, false);
    }

    Map<String, Object> buildDeterministicSummary(Map<String, Object> existing,
                                                  List<CopilotConversationTurn> visibleTurns,
                                                  boolean hasNewerTurnsAfterCompact) {
        Map<String, String> orchardProfile = new LinkedHashMap<>();
        if (existing.get("orchardProfile") instanceof Map<?, ?> prevProf) {
            prevProf.forEach((k, v) -> {
                if (k != null && v != null && !String.valueOf(v).isBlank()) {
                    orchardProfile.put(String.valueOf(k), String.valueOf(v));
                }
            });
        }
        LinkedHashSet<String> constraints = new LinkedHashSet<>(stringList(existing.get("constraints")));
        LinkedHashSet<String> decidedActions = new LinkedHashSet<>(stringList(existing.get("decidedActions")));
        LinkedHashSet<String> referencedDocs = new LinkedHashSet<>(stringList(existing.get("referencedDocs")));
        // Never accumulate stale historical openQuestions across compaction boundaries (prevents Turn 15->16 replay).
        LinkedHashSet<String> openQuestions = new LinkedHashSet<>();
        LinkedHashSet<String> keyFacts = new LinkedHashSet<>(stringList(existing.get("keyFacts")));

        for (int i = 0; i < visibleTurns.size(); i++) {
            CopilotConversationTurn turn = visibleTurns.get(i);
            String text = turn.getMessage() == null ? "" : turn.getMessage().replaceAll("\\s+", " ").trim();
            if (text.isEmpty()) continue;

            Matcher docM = DOC_TITLE_PATTERN.matcher(text);
            while (docM.find() && referencedDocs.size() < 10) {
                String doc = docM.group(1) != null ? docM.group(1) : docM.group(2);
                if (doc != null && !doc.isBlank()) referencedDocs.add(doc.trim());
            }
            Matcher areaM = AREA_PATTERN.matcher(text);
            if (areaM.find()) orchardProfile.putIfAbsent("scale", areaM.group(1).trim());

            Matcher slopeM = SLOPE_PATTERN.matcher(text);
            if (slopeM.find()) orchardProfile.putIfAbsent("terrain", slopeM.group(1).trim());

            if (text.contains("脆李")) orchardProfile.putIfAbsent("crop", "巫山脆李");
            else if (text.contains("柑橘")) orchardProfile.putIfAbsent("crop", "柑橘");

            Matcher phiM = PHI_OR_HARVEST_PATTERN.matcher(text);
            while (phiM.find() && constraints.size() < 10) {
                constraints.add(phiM.group(1).trim());
            }
            Matcher conM = CONSTRAINT_PATTERN.matcher(text);
            while (conM.find() && constraints.size() < 10) {
                constraints.add(conM.group(1).trim());
            }

            if ("USER".equalsIgnoreCase(turn.getRole())) {
                String shortQ = text.length() > 70 ? text.substring(0, 70) + "…" : text;
                boolean answeredByNext = hasNewerTurnsAfterCompact
                        || ((i + 1 < visibleTurns.size())
                        && "ASSISTANT".equalsIgnoreCase(visibleTurns.get(i + 1).getRole()));
                // Only record genuinely unanswered questions in openQuestions (prevents P1 #3 topic drift!)
                if (!answeredByNext && (text.contains("？") || text.contains("?") || text.contains("怎么") || text.contains("如何"))) {
                    if (openQuestions.size() >= 4) {
                        Iterator<String> it = openQuestions.iterator();
                        if (it.hasNext()) { it.next(); it.remove(); }
                    }
                    openQuestions.add(shortQ);
                } else if (!answeredByNext) {
                    keyFacts.add(shortQ);
                }
            } else if ("ASSISTANT".equalsIgnoreCase(turn.getRole())) {
                String firstSentence = firstSentence(text, 80);
                if (!firstSentence.isBlank()) {
                    if (containsAny(firstSentence, "建议", "推荐", "优先", "方案", "安排", "喷施", "施肥", "修剪", "采收", "防控")) {
                        decidedActions.add(firstSentence);
                    } else {
                        keyFacts.add(firstSentence);
                    }
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orchardProfile", orchardProfile);
        out.put("constraints", trimSet(constraints, 10));
        out.put("decidedActions", trimSet(decidedActions, 10));
        out.put("referencedDocs", trimSet(referencedDocs, 10));
        out.put("openQuestions", trimSet(openQuestions, 6));
        out.put("keyFacts", trimSet(keyFacts, 10));
        return out;
    }

    private Map<String, Object> normalizeSummaryMap(Map<String, Object> existing,
                                                    Map<String, Object> fresh,
                                                    int effectiveRounds,
                                                    int totalVisibleTokens,
                                                    String source,
                                                    boolean hasNewerTurnsAfterCompact) {
        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("schemaVersion", SCHEMA_VERSION);
        merged.put("summarizedThroughTurn", effectiveRounds);
        merged.put("estimatedVisibleTokens", totalVisibleTokens);
        merged.put("compactedAt", Instant.now().toString());
        merged.put("compactor", source);
        merged.put("usageNote", "以下仅为较早历史轮次的背景归档，绝非本轮待回答问题；请始终以最后一条用户消息为当前提问主题，切勿复述上一轮已答复内容。");

        if (existing.get("topic") != null) merged.put("topic", existing.get("topic"));
        if (existing.get("resolvedEntityIds") != null) merged.put("resolvedEntityIds", existing.get("resolvedEntityIds"));
        if (existing.get("lastOutcome") != null) merged.put("lastOutcome", existing.get("lastOutcome"));
        // Intentionally omit legacy `pendingQuestion` from rolling archive so old clarifications never hijack new turns.

        Map<String, Object> profile = new LinkedHashMap<>();
        if (existing.get("orchardProfile") instanceof Map<?, ?> m) {
            m.forEach((k, v) -> { if (k != null && v != null && !String.valueOf(v).isBlank()) profile.put(String.valueOf(k), v); });
        }
        if (fresh.get("orchardProfile") instanceof Map<?, ?> m) {
            m.forEach((k, v) -> { if (k != null && v != null && !String.valueOf(v).isBlank()) profile.put(String.valueOf(k), v); });
        }
        merged.put("orchardProfile", profile);
        merged.put("constraints", mergeLists(existing.get("constraints"), fresh.get("constraints"), 10));
        merged.put("decidedActions", mergeLists(existing.get("decidedActions"), fresh.get("decidedActions"), 10));
        merged.put("referencedDocs", mergeLists(existing.get("referencedDocs"), fresh.get("referencedDocs"), 10));
        // When compacting strictly older turns, never re-inject historical openQuestions into the prompt archive.
        merged.put("openQuestions", hasNewerTurnsAfterCompact ? List.of() : trimSet(new LinkedHashSet<>(stringList(fresh.get("openQuestions"))), 4));
        merged.put("keyFacts", mergeLists(existing.get("keyFacts"), fresh.get("keyFacts"), 10));
        return merged;
    }

    private Map<String, Object> parseExistingSummary(String raw) {
        if (raw == null || raw.isBlank() || "{}".equals(raw.trim())) return new LinkedHashMap<>();
        try {
            return mapper.readValue(raw, new TypeReference<>() {});
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    private List<String> mergeLists(Object prev, Object next, int max) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        set.addAll(stringList(prev));
        set.addAll(stringList(next));
        return trimSet(set, max);
    }

    private List<String> stringList(Object raw) {
        if (!(raw instanceof Iterable<?> iterable)) return List.of();
        List<String> out = new ArrayList<>();
        for (Object item : iterable) {
            if (item == null) continue;
            String s = String.valueOf(item).trim();
            if (!s.isEmpty()) out.add(s.length() > 90 ? s.substring(0, 90) + "…" : s);
        }
        return out;
    }

    private List<String> trimSet(LinkedHashSet<String> set, int max) {
        List<String> list = new ArrayList<>(set);
        return list.size() <= max ? list : list.subList(list.size() - max, list.size());
    }

    private String firstSentence(String text, int maxLen) {
        if (text == null || text.isBlank()) return "";
        String cleaned = text.replaceAll("^[#*\\-\\s]+", "").trim();
        int idx = -1;
        for (char sep : new char[]{'。', '！', '；', '\n'}) {
            int pos = cleaned.indexOf(sep);
            if (pos > 8 && (idx < 0 || pos < idx)) idx = pos;
        }
        String candidate = idx > 0 ? cleaned.substring(0, idx + 1) : cleaned;
        return candidate.length() <= maxLen ? candidate : candidate.substring(0, maxLen) + "…";
    }

    private boolean containsAny(String text, String... words) {
        for (String w : words) if (text.contains(w)) return true;
        return false;
    }

    private int intVal(Object val, int fallback) {
        if (val instanceof Number n) return n.intValue();
        if (val == null) return fallback;
        try { return Integer.parseInt(String.valueOf(val)); } catch (Exception ex) { return fallback; }
    }

    private String resolveApiKey() {
        String envKey = System.getenv("FARMAP_OPENCODE_API_KEY");
        if (envKey != null && !envKey.isBlank()) return envKey.trim();
        String alt = System.getenv("opencode_apikey");
        if (alt != null && !alt.isBlank()) return alt.trim();
        return openCodeApiKey == null ? "" : openCodeApiKey.trim();
    }

    public void setTokenThresholdForTest(int tokenThreshold) { this.tokenThreshold = tokenThreshold; }
    public void setTurnIntervalForTest(int turnInterval) { this.turnInterval = turnInterval; }
}
