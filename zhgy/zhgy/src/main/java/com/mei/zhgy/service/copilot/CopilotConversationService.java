package com.mei.zhgy.service.copilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** V1 bounded conversation lifecycle, ownership, idempotency and optimistic versioning. */
@Service
public class CopilotConversationService {
    /** Conversation context is durable; expiry is a renewable inactivity window, not deletion. */
    private static final Duration TTL = Duration.ofDays(30);
    public static final String PROACTIVE_REMINDER_PREFIX = "proactive-reminders-user-";
    public static final String PROACTIVE_REMINDER_TITLE = "农事日程提醒";
    private final CopilotConversationRepository repository;
    private final CopilotContextAssembler assembler;
    private final ObjectMapper mapper;

    @Autowired
    public CopilotConversationService(CopilotConversationRepository repository, CopilotContextAssembler assembler, ObjectMapper mapper) {
        this.repository = repository;
        this.assembler = assembler;
        this.mapper = mapper == null ? new ObjectMapper().findAndRegisterModules() : mapper;
    }

    public CopilotConversationService(CopilotConversationRepository repository) {
        this(repository, new CopilotContextAssembler(
                CopilotContextAssembler.DEFAULT_MAX_RECENT_MESSAGES,
                CopilotContextAssembler.DEFAULT_HISTORY_TOKEN_BUDGET), new ObjectMapper().findAndRegisterModules());
    }

    public ConversationHandle begin(CopilotRouteRequest request, Long userId) {
        String conversationId = normalize(request == null ? null : request.getConversationId());
        CopilotConversationSnapshot snapshot = conversationId == null ? create(userId) : resumeIfExpired(load(conversationId, userId));
        String clientMessageId = normalize(request == null ? null : request.getClientMessageId());
        if (clientMessageId != null) {
            Optional<CopilotConversationTurn> prior = repository.findByClientMessageId(snapshot.getConversationId(), userId, clientMessageId);
            if (prior.isPresent() && prior.get().getResultJson() != null) {
                try {
                    CopilotRouteResult cached = mapper.readValue(prior.get().getResultJson(), CopilotRouteResult.class);
                    cached.setConversationId(snapshot.getConversationId());
                    cached.setTurnId(prior.get().getTurnId());
                    cached.setContextVersion(snapshot.getVersion());
                    cached.setMemoryStatus("DUPLICATE_REPLAY");
                    return new ConversationHandle(snapshot, cached);
                } catch (Exception ignored) {
                    throw new CopilotConversationException("CONVERSATION_CONFLICT", "重复请求结果不可恢复，请重试新的 clientMessageId。", 409);
                }
            }
        }
        if (request != null && request.getContextVersion() != null && request.getContextVersion() != snapshot.getVersion()) {
            throw new CopilotConversationException("CONVERSATION_CONFLICT", "conversation 上下文版本已变化，请刷新后重试。", 409);
        }
        snapshot.setPendingClarification(expirePending(snapshot));
        return new ConversationHandle(snapshot, null);
    }

    public CopilotConversationSnapshot create(Long userId) {
        Instant now = Instant.now();
        CopilotConversationSnapshot snapshot = CopilotConversationSnapshot.builder()
                .conversationId("conversation-" + UUID.randomUUID()).userId(userId).status("ACTIVE")
                .activeContext(new CopilotStableContext()).summary("{}").summaryVersion(0).turnCount(0).version(0)
                .createdAt(now).updatedAt(now).expiresAt(now.plus(TTL)).recentTurns(new ArrayList<>()).build();
        return repository.create(snapshot);
    }

    private CopilotActivityJournal activityJournal;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setActivityJournal(CopilotActivityJournal journal) { this.activityJournal = journal; }

    private CopilotRollingSummaryService rollingSummaryService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRollingSummaryService(CopilotRollingSummaryService rollingSummaryService) {
        this.rollingSummaryService = rollingSummaryService;
    }

    public void recordActivity(String conversationId, Long userId, Map<String, Object> event) {
        load(conversationId, userId);
        if (activityJournal != null) {
            Map<String, Object> safe = new LinkedHashMap<>(event);
            if (safe.get("message") instanceof String text) safe.put("message", redact(text));
            activityJournal.append(conversationId, userId, safe);
        }
    }

    public CopilotConversationView view(String conversationId, Long userId) {
        return view(conversationId, userId, true);
    }

    public CopilotConversationView runtimeView(String conversationId, Long userId) {
        return view(conversationId, userId, false);
    }

    private CopilotConversationView view(String conversationId, Long userId, boolean includeHistory) {
        CopilotConversationSnapshot snapshot = resumeIfExpired(load(conversationId, userId));
        CopilotContextAssembler.AssembledContext context = assembler.assemble(snapshot, null, includeHistory);
        return CopilotConversationView.builder().conversationId(snapshot.getConversationId()).status(snapshot.getStatus())
                .activeContext(context.activeContext()).lastIntent(snapshot.getLastIntent()).summary(snapshot.getSummary())
                .summaryVersion(snapshot.getSummaryVersion()).turnCount(snapshot.getTurnCount()).contextVersion(snapshot.getVersion())
                .pendingClarification(context.pendingClarification()).recentTurns(context.recentTurns())
                .historyTurns(includeHistory ? exposeResponseMetadata(repository.allTurns(conversationId, userId)) : null)
                .relevantLongTermMemories(context.relevantLongTermMemories())
                .runtimeActivity(includeHistory && activityJournal != null ? activityJournal.read(conversationId, userId) : null).build();
    }

    /** Returns only rows owned by this user. Always pins the dedicated proactive reminder thread at top. */
    public List<CopilotConversationListItem> list(Long userId, int limit) {
        if (userId != null) {
            try { ensureProactiveReminderConversation(userId); } catch (Exception ignored) {}
        }
        int safeLimit = Math.max(1, Math.min(limit, 50));
        List<CopilotConversationSnapshot> snapshots = new ArrayList<>(repository.list(userId, safeLimit));
        snapshots.sort((a, b) -> {
            boolean aRem = isProactiveReminderConversation(a.getConversationId());
            boolean bRem = isProactiveReminderConversation(b.getConversationId());
            if (aRem != bRem) return aRem ? -1 : 1;
            if (a.isPinned() != b.isPinned()) return a.isPinned() ? -1 : 1;
            Instant au = a.getUpdatedAt() == null ? Instant.EPOCH : a.getUpdatedAt();
            Instant bu = b.getUpdatedAt() == null ? Instant.EPOCH : b.getUpdatedAt();
            return bu.compareTo(au);
        });
        return snapshots.stream()
                .map(snapshot -> CopilotConversationListItem.builder()
                        .conversationId(snapshot.getConversationId())
                        .title(isProactiveReminderConversation(snapshot.getConversationId())
                                ? PROACTIVE_REMINDER_TITLE
                                : (snapshot.getCustomTitle() != null && !snapshot.getCustomTitle().isBlank()
                                ? snapshot.getCustomTitle().trim() : historyTitle(snapshot, userId)))
                        .pinned(snapshot.isPinned() || isProactiveReminderConversation(snapshot.getConversationId()))
                        .status(expired(snapshot) ? "INACTIVE" : snapshot.getStatus())
                        .lastIntent(snapshot.getLastIntent())
                        .turnCount(snapshot.getTurnCount())
                        .updatedAt(snapshot.getUpdatedAt())
                        .activeContext(snapshot.getActiveContext() == null ? null : snapshot.getActiveContext().copy())
                        .build())
                .toList();
    }

    public static boolean isProactiveReminderConversation(String conversationId) {
        return conversationId != null && conversationId.startsWith(PROACTIVE_REMINDER_PREFIX);
    }

    public static String proactiveReminderConversationId(Long userId) {
        return PROACTIVE_REMINDER_PREFIX + userId;
    }

    public synchronized String ensureProactiveReminderConversation(Long userId) {
        String convId = proactiveReminderConversationId(userId);
        Optional<CopilotConversationSnapshot> existing = repository.find(convId, userId);
        if (existing.isPresent()) {
            CopilotConversationSnapshot snap = existing.get();
            if (!PROACTIVE_REMINDER_TITLE.equals(snap.getCustomTitle())) {
                repository.rename(convId, userId, PROACTIVE_REMINDER_TITLE);
            }
            if (!snap.isPinned()) {
                repository.setPinned(convId, userId, true);
            }
            return convId;
        }
        Instant now = Instant.now();
        CopilotConversationSnapshot snapshot = CopilotConversationSnapshot.builder()
                .conversationId(convId)
                .userId(userId)
                .status("ACTIVE")
                .customTitle(PROACTIVE_REMINDER_TITLE)
                .pinned(true)
                .activeContext(new CopilotStableContext())
                .lastIntent(CopilotIntent.OPERATIONS_STATUS_QUERY)
                .summary("{}")
                .summaryVersion(0)
                .turnCount(0)
                .version(0)
                .createdAt(now)
                .updatedAt(now)
                .expiresAt(now.plus(Duration.ofDays(3650)))
                .recentTurns(new ArrayList<>())
                .build();
        try {
            repository.create(snapshot);
        } catch (Exception ignored) {
            // Concurrent creation race: proceed to enforce title & pin
        }
        repository.rename(convId, userId, PROACTIVE_REMINDER_TITLE);
        repository.setPinned(convId, userId, true);
        // Seed a concise welcome assistant turn if empty so opening the thread immediately explains its purpose.
        if (repository.allTurns(convId, userId).isEmpty()) {
            String welcome = "您好！这里是您的专属 **「农事日程提醒」** 对话窗口。\n\n"
                    + "- 当您或 Agent 设定的未来农事计划临近提醒时间（默认计划当天 **08:00**）时，我会主动在这里给您发送带实时气象核验的执行提醒。\n"
                    + "- 您可以直接在这里用自然语言告诉我：**查看排期、新增计划、修改时间、标记开始/完成，或删除计划**。";
            Map<String, Object> part = new LinkedHashMap<>();
            part.put("type", "text");
            part.put("id", "proactive-welcome-1");
            part.put("markdown", welcome);
            part.put("citations", List.of());
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("schemaVersion", 1);
            metadata.put("messageParts", List.of(part));
            appendAssistantAnswer(convId, userId, CopilotIntent.OPERATIONS_STATUS_QUERY, "proactive-welcome", welcome, metadata);
        }
        return convId;
    }

    public String appendProactiveReminderTurn(Long userId, String traceId, String markdown, Map<String, Object> uiBlock) {
        String convId = ensureProactiveReminderConversation(userId);
        List<Map<String, Object>> parts = new ArrayList<>();
        Map<String, Object> textPart = new LinkedHashMap<>();
        textPart.put("type", "text");
        textPart.put("id", "proactive-text-" + UUID.randomUUID());
        textPart.put("markdown", markdown);
        textPart.put("citations", List.of());
        parts.add(textPart);

        List<Map<String, Object>> blocks = new ArrayList<>();
        if (uiBlock != null && !uiBlock.isEmpty()) {
            blocks.add(uiBlock);
            Map<String, Object> blockPart = new LinkedHashMap<>();
            blockPart.put("type", "ui_block");
            blockPart.put("blockKey", String.valueOf(uiBlock.getOrDefault("blockKey", "proactive-block")));
            blockPart.put("block", uiBlock);
            blockPart.put("citations", List.of());
            parts.add(blockPart);
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("schemaVersion", 1);
        metadata.put("messageParts", parts);
        if (!blocks.isEmpty()) metadata.put("uiBlocks", blocks);
        appendAssistantAnswer(convId, userId, CopilotIntent.OPERATIONS_STATUS_QUERY, traceId, markdown, metadata);
        return convId;
    }

    /** Explicit history selection renews the activity window and returns its bounded context. */
    public CopilotConversationView resume(String conversationId, Long userId) {
        return view(conversationId, userId);
    }

    public void rename(String conversationId, Long userId, String rawTitle) {
        String title = rawTitle == null ? "" : rawTitle.trim();
        if (title.isEmpty() || title.length() > 120) {
            throw new CopilotConversationException("INVALID_TITLE", "会话标题需在 1 至 120 个字符之间。", 400);
        }
        if (!repository.rename(conversationId, userId, title)) {
            throw new CopilotConversationException("CONVERSATION_NOT_FOUND", "未找到该历史会话。", 404);
        }
    }

    public void setPinned(String conversationId, Long userId, boolean pinned) {
        if (isProactiveReminderConversation(conversationId) && !pinned) {
            return;
        }
        if (!repository.setPinned(conversationId, userId, pinned)) {
            throw new CopilotConversationException("CONVERSATION_NOT_FOUND", "未找到该历史会话。", 404);
        }
    }

    public void delete(String conversationId, Long userId) {
        if (isProactiveReminderConversation(conversationId)) {
            throw new CopilotConversationException("PROTECTED_CONVERSATION", "专属「农事日程提醒」会话已固定，不支持删除。", 400);
        }
        if (!repository.delete(conversationId, userId)) {
            throw new CopilotConversationException("CONVERSATION_NOT_FOUND", "未找到该历史会话。", 404);
        }
    }

    public CopilotContextAssembler.AssembledContext assemble(CopilotConversationSnapshot snapshot, CopilotPageContext page) {
        return assembler.assemble(snapshot, page);
    }

    /**
     * Aggregated conversation-level observability analytics (P2 #9):
     * Token estimates, tool success rate, average latency / TTFT, citation hits (SYS / USR / SESSION),
     * and rolling summary state across all turns of a conversation.
     */
    public Map<String, Object> analytics(String conversationId, Long userId) {
        CopilotConversationSnapshot snapshot = load(conversationId, userId);
        List<CopilotConversationTurn> turns = exposeResponseMetadata(repository.allTurns(conversationId, userId));

        int userTurns = 0;
        int assistantTurns = 0;
        long totalInputTokensEst = 0;
        long totalOutputTokensEst = 0;
        long totalReportedInputTokens = 0;
        long totalReportedOutputTokens = 0;
        long latencySum = 0;
        int latencyCount = 0;
        long ttftSum = 0;
        int ttftCount = 0;
        int toolCallsTotal = 0;
        int toolCallsSucceeded = 0;
        int toolCallsFailed = 0;
        int sysHits = 0;
        int usrHits = 0;
        int sessionHits = 0;

        for (CopilotConversationTurn turn : turns) {
            if ("USER".equalsIgnoreCase(turn.getRole())) {
                userTurns++;
                continue;
            }
            if (!"ASSISTANT".equalsIgnoreCase(turn.getRole())) continue;
            assistantTurns++;
            Map<String, Object> meta = turn.getResponseMetadata();
            Object rawTel = meta == null ? null : meta.get("telemetry");
            if (rawTel instanceof Map<?, ?> tel) {
                totalInputTokensEst += toLong(tel.get("inputTokensEst"), 0);
                totalOutputTokensEst += toLong(tel.get("outputTokensEst"), CopilotContextAssembler.estimateTokens(turn.getMessage()));
                totalReportedInputTokens += toLong(tel.get("inputTokens"), 0);
                totalReportedOutputTokens += toLong(tel.get("outputTokens"), 0);
                long lat = toLong(tel.get("latencyMs"), toLong(tel.get("totalLatencyMs"), -1));
                if (lat >= 0) { latencySum += lat; latencyCount++; }
                long ttft = toLong(tel.get("ttftMs"), -1);
                if (ttft >= 0) { ttftSum += ttft; ttftCount++; }

                int tc;
                int ts = 0;
                int tf = 0;
                if (tel.get("toolCalls") instanceof List<?> list && !list.isEmpty()) {
                    tc = list.size();
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> tm) {
                            String st = String.valueOf(tm.get("status"));
                            boolean benignEmpty = isBenignEmptyToolCall(tm);
                            if ("completed".equalsIgnoreCase(st) || "done".equalsIgnoreCase(st) || benignEmpty) {
                                ts++;
                            } else if ("failed".equalsIgnoreCase(st)) {
                                tf++;
                            }
                        }
                    }
                } else {
                    tc = (int) toLong(tel.get("toolCallCount"), 0);
                    ts = (int) toLong(tel.get("toolSuccessCount"), 0);
                    tf = (int) toLong(tel.get("toolFailureCount"), 0);
                }
                if (tc > 0) {
                    toolCallsTotal += tc;
                    toolCallsSucceeded += ts;
                    toolCallsFailed += tf;
                }
                if (tel.get("docHits") instanceof Map<?, ?> hits) {
                    sysHits += (int) toLong(hits.get("sys"), 0);
                    usrHits += (int) toLong(hits.get("usr"), 0);
                    sessionHits += (int) toLong(hits.get("session"), 0);
                }
            } else {
                totalOutputTokensEst += CopilotContextAssembler.estimateTokens(turn.getMessage());
            }
        }

        boolean hasSemanticSummary = snapshot.getSummary() != null && snapshot.getSummary().contains("\"schemaVersion\":2");
        double toolSuccessRate = toolCallsTotal > 0 ? Math.round((toolCallsSucceeded * 10000.0) / toolCallsTotal) / 100.0 : 100.0;

        Map<String, Object> docHits = new LinkedHashMap<>();
        docHits.put("sys", sysHits);
        docHits.put("usr", usrHits);
        docHits.put("session", sessionHits);
        docHits.put("total", sysHits + usrHits + sessionHits);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("conversationId", conversationId);
        out.put("effectiveTurns", snapshot.getTurnCount());
        out.put("userTurns", userTurns);
        out.put("assistantTurns", assistantTurns);
        out.put("totalInputTokensEst", totalInputTokensEst);
        out.put("totalOutputTokensEst", totalOutputTokensEst);
        out.put("totalReportedInputTokens", totalReportedInputTokens);
        out.put("totalReportedOutputTokens", totalReportedOutputTokens);
        out.put("avgLatencyMs", latencyCount > 0 ? Math.round((double) latencySum / latencyCount) : 0L);
        out.put("avgTtftMs", ttftCount > 0 ? Math.round((double) ttftSum / ttftCount) : 0L);
        out.put("toolCallsTotal", toolCallsTotal);
        out.put("toolCallsSucceeded", toolCallsSucceeded);
        out.put("toolCallsFailed", toolCallsFailed);
        out.put("toolSuccessRatePct", toolSuccessRate);
        out.put("docHits", docHits);
        out.put("summaryVersion", snapshot.getSummaryVersion());
        out.put("hasSemanticSummary", hasSemanticSummary);
        return out;
    }

    private boolean isBenignEmptyToolCall(Map<?, ?> tm) {
        if (tm == null) return false;
        Object errCode = tm.get("errorCode");
        if (errCode != null && !String.valueOf(errCode).isBlank()) return false;
        if (Boolean.TRUE.equals(tm.get("empty"))) return true;
        if (tm.get("hitCount") instanceof Number n && n.intValue() == 0) return true;
        String summary = tm.get("summary") == null ? "" : String.valueOf(tm.get("summary"));
        String name = tm.get("name") == null ? "" : String.valueOf(tm.get("name"));
        boolean retrievalTool = java.util.Set.of(
                "search_multimodal_knowledge", "search_session_document", "search_agricultural_knowledge",
                "read_agricultural_knowledge", "query_agronomy_ontology", "search_historical_cases",
                "lookup_reference_atlas", "web_search"
        ).contains(name);
        return retrievalTool && summary.matches(".*(?:未命中|命中\\s*0\\s*条|无匹配).*");
    }

    private long toLong(Object val, long fallback) {
        if (val instanceof Number n) return n.longValue();
        if (val == null) return fallback;
        try { return Long.parseLong(String.valueOf(val)); } catch (Exception ex) { return fallback; }
    }

    public void commit(ConversationHandle handle, CopilotRouteRequest request, CopilotRouteResult result) {
        if (handle == null || handle.duplicateResult() != null) return;
        CopilotConversationSnapshot current = handle.snapshot();
        CopilotConversationSnapshot next = current.copy();
        next.setVersion(current.getVersion() + 1);
        next.setTurnCount(current.getTurnCount() + 1);
        next.setUpdatedAt(Instant.now());
        next.setExpiresAt(next.getUpdatedAt().plus(TTL));
        next.setLastIntent(result.getIntent());
        if ((result.getResolutionStatus() == CopilotResolutionStatus.RESOLVED || result.getResolutionStatus() == CopilotResolutionStatus.CLARIFICATION_REQUIRED) && result.getResolvedContext() != null) {
            next.setActiveContext(result.getResolvedContext().copy());
            next.getActiveContext().setLastIntent(result.getIntent());
            next.getActiveContext().setUpdatedAt(next.getUpdatedAt());
        }
        if (result.isRequiresClarification()) {
            // Keep the existing nullable pending columns as the durable state
            // boundary. ACTION is distinct from recommendation clarification
            // so a short confirmation such as “对/确认” can resume the
            // original task request instead of being routed as casual chat.
            String type = result.getIntent() == CopilotIntent.ACTION_REQUEST ? "ACTION"
                    : result.getIntent() == CopilotIntent.RECOMMENDATION_QUERY ? "RECOMMENDATION" : "CONTEXT";
            next.setPendingClarification(CopilotPendingClarification.builder().type(type)
                    .question(result.getClarificationQuestion()).createdAtTurn(next.getTurnCount()).expiresAfterTurns(3).build());
        } else {
            next.setPendingClarification(null);
        }
        next.setSummary(summary(current.getSummary(), next, result));
        next.setSummaryVersion(current.getSummaryVersion() + 1);
        String clientMessageId = normalize(request == null ? null : request.getClientMessageId());
        String userTurnId = "turn-" + UUID.randomUUID();
        String traceId = result.getTraceId();
        Instant now = Instant.now();
        CopilotConversationTurn userTurn = CopilotConversationTurn.builder().turnId(userTurnId)
                .conversationId(next.getConversationId()).userId(next.getUserId()).role("USER")
                .message(redact(request == null ? "" : request.getMessage())).intent(result.getIntent()).traceId(traceId)
                .clientMessageId(clientMessageId).resultJson(write(result)).createdAt(now).build();
        CopilotConversationTurn assistantTurn = CopilotConversationTurn.builder().turnId("turn-" + UUID.randomUUID())
                .conversationId(next.getConversationId()).userId(next.getUserId()).role("ASSISTANT")
                .message(assistantMessage(result)).intent(result.getIntent()).traceId(traceId).createdAt(now).build();
        // This is a routing/audit event, not the final assistant answer. The
        // controller appends the real streamed/generated response separately.
        assistantTurn.setRole("SYSTEM_EVENT");
        if (!repository.commit(next, current.getVersion(), List.of(userTurn, assistantTurn))) {
            throw new CopilotConversationException("CONVERSATION_CONFLICT", "conversation 上下文已被其他请求更新，请刷新后重试。", 409);
        }
        result.setConversationId(next.getConversationId());
        result.setTurnId(userTurnId);
        result.setContextVersion(next.getVersion());
        result.setMemoryStatus("PERSISTED");
    }

    public void updatePersistedResult(CopilotRouteResult result, Long userId) {
        if (result == null || result.getConversationId() == null || result.getTurnId() == null) return;
        try { repository.updateResult(result.getConversationId(), result.getTurnId(), userId, mapper.writeValueAsString(result)); }
        catch (Exception ignored) { /* response remains authoritative; the original turn is still persisted */ }
    }

    public void appendAssistantAnswer(String conversationId, Long userId, CopilotIntent intent, String traceId, String message) {
        appendAssistantAnswer(conversationId, userId, intent, traceId, message, null);
    }

    /**
     * Appends the visible answer and a deliberately small, safe response
     * envelope. Internal route results remain hidden in resultJson; the
     * envelope is projected only when a conversation is restored.
     */
    public void appendAssistantAnswer(String conversationId, Long userId, CopilotIntent intent, String traceId,
                                      String message, Map<String, Object> responseMetadata) {
        if (normalize(conversationId) == null || normalize(message) == null) return;
        load(conversationId, userId);
        repository.appendTurn(CopilotConversationTurn.builder()
                .turnId("turn-" + UUID.randomUUID()).conversationId(conversationId).userId(userId)
                .role("ASSISTANT").message(redact(message)).intent(intent).traceId(traceId)
                .resultJson(writeResponseMetadata(responseMetadata))
                .createdAt(Instant.now()).build());
        if (rollingSummaryService != null) {
            rollingSummaryService.maybeSummarizeAsync(conversationId, userId, repository);
        }
    }

    public void updateAssistantUiBlocks(String conversationId, Long userId, String traceId, List<Map<String, Object>> blocks) {
        load(conversationId, userId);
        List<CopilotConversationTurn> turns = repository.allTurns(conversationId, userId);
        for (int i = turns.size() - 1; i >= 0; i--) {
            CopilotConversationTurn turn = turns.get(i);
            if (!"ASSISTANT".equalsIgnoreCase(turn.getRole()) || !java.util.Objects.equals(traceId, turn.getTraceId())) continue;
            try {
                Map<String, Object> metadata = turn.getResultJson() == null ? new LinkedHashMap<>()
                        : mapper.readValue(turn.getResultJson(), new TypeReference<>() {});
                metadata.put("uiBlocks", blocks);
                repository.updateAssistantMetadata(conversationId, turn.getTurnId(), userId, mapper.writeValueAsString(metadata));
            } catch (Exception error) { throw new IllegalStateException("Unable to persist UI blocks", error); }
            return;
        }
    }

    private List<CopilotConversationTurn> exposeResponseMetadata(List<CopilotConversationTurn> turns) {
        if (turns == null || turns.isEmpty()) return List.of();
        return turns.stream().map(this::exposeResponseMetadata).toList();
    }

    private CopilotConversationTurn exposeResponseMetadata(CopilotConversationTurn turn) {
        if (turn == null || !"ASSISTANT".equalsIgnoreCase(turn.getRole())
                || normalize(turn.getResultJson()) == null) return turn;
        try {
            Map<String, Object> persisted = mapper.readValue(turn.getResultJson(), new TypeReference<>() {});
            Map<String, Object> safe = new LinkedHashMap<>();
            copyResponseField(persisted, safe, "schemaVersion");
            copyResponseField(persisted, safe, "referenceImages");
            copyResponseField(persisted, safe, "uiBlocks");
            copyResponseField(persisted, safe, "presentation");
            copyResponseField(persisted, safe, "messageParts");
            copyResponseField(persisted, safe, "referenceImageNotice");
            copyResponseField(persisted, safe, "referenceImageStatus");
            copyResponseField(persisted, safe, "referenceImageMatch");
            copyResponseFieldIncludingNull(persisted, safe, "knowledgeCount");
            copyResponseFieldIncludingNull(persisted, safe, "knowledgeStatus");
            copyResponseField(persisted, safe, "telemetry");
            if (!safe.isEmpty()) turn.setResponseMetadata(safe);
        } catch (Exception ignored) {
            // Older assistant turns and malformed optional metadata remain
            // valid text-only history entries.
        }
        return turn;
    }

    private void copyResponseField(Map<String, Object> source, Map<String, Object> target, String field) {
        if (source != null && source.containsKey(field) && source.get(field) != null) target.put(field, source.get(field));
    }

    private void copyResponseFieldIncludingNull(Map<String, Object> source, Map<String, Object> target, String field) {
        if (source != null && source.containsKey(field)) target.put(field, source.get(field));
    }

    private String writeResponseMetadata(Map<String, Object> responseMetadata) {
        if (responseMetadata == null || responseMetadata.isEmpty()) return null;
        try { return mapper.writeValueAsString(responseMetadata); }
        catch (Exception ignored) { return null; }
    }

    private CopilotConversationSnapshot load(String conversationId, Long userId) {
        return repository.find(conversationId, userId).orElseThrow(() -> new CopilotConversationException("CONVERSATION_NOT_FOUND", "conversation 不存在或不属于当前用户。", 404));
    }

    private CopilotConversationSnapshot resumeIfExpired(CopilotConversationSnapshot snapshot) {
        if (!expired(snapshot)) return snapshot;
        CopilotConversationSnapshot next = snapshot.copy();
        Instant now = Instant.now();
        next.setStatus("ACTIVE");
        next.setUpdatedAt(now);
        next.setExpiresAt(now.plus(TTL));
        next.setVersion(snapshot.getVersion() + 1);
        if (!repository.commit(next, snapshot.getVersion(), List.of())) {
            throw new CopilotConversationException("CONVERSATION_CONFLICT", "conversation 正在被其他请求恢复，请重试。", 409);
        }
        return next;
    }

    private String historyTitle(CopilotConversationSnapshot snapshot, Long userId) {
        String fallback = snapshot.getActiveContext() != null && normalize(snapshot.getActiveContext().getFieldId()) != null
                ? "地块 " + snapshot.getActiveContext().getFieldId() + " 的农事对话"
                : "新农事对话";
        String raw = repository.firstUserMessage(snapshot.getConversationId(), userId).orElse(fallback);
        String compact = raw.replaceAll("\\s+", " ").trim();
        if (compact.isEmpty()) return fallback;
        return compact.length() <= 34 ? compact : compact.substring(0, 34) + "…";
    }

    private boolean expired(CopilotConversationSnapshot snapshot) {
        return snapshot == null || !"ACTIVE".equals(snapshot.getStatus()) || snapshot.getExpiresAt() != null && snapshot.getExpiresAt().isBefore(Instant.now());
    }

    private CopilotPendingClarification expirePending(CopilotConversationSnapshot snapshot) {
        CopilotPendingClarification pending = snapshot.getPendingClarification();
        if (pending == null) return null;
        return snapshot.getTurnCount() - pending.getCreatedAtTurn() >= pending.getExpiresAfterTurns() ? null : pending;
    }

    private String summary(String existingSummaryJson, CopilotConversationSnapshot snapshot, CopilotRouteResult result) {
        Map<String, Object> value = new LinkedHashMap<>();
        if (existingSummaryJson != null && !existingSummaryJson.isBlank() && !"{}".equals(existingSummaryJson.trim())) {
            try {
                Map<String, Object> prev = mapper.readValue(existingSummaryJson, new TypeReference<>() {});
                if (prev != null) value.putAll(prev);
            } catch (Exception ignored) { /* start fresh if corrupted */ }
        }
        value.put("topic", result.getIntent() == null ? null : result.getIntent().name());
        value.put("userGoals", result.getIntent() == null ? List.of() : List.of(result.getIntent().name()));
        value.put("resolvedEntityIds", snapshot.getActiveContext());
        value.put("lastOutcome", result.getAllowedNextAction());
        value.put("pendingQuestion", snapshot.getPendingClarification() == null ? null : snapshot.getPendingClarification().getQuestion());
        // Preserve semantic rolling summary fields when present; otherwise keep lightweight context marker
        if (!value.containsKey("schemaVersion")) {
            value.putIfAbsent("confirmedFacts", List.of("server_validated_context"));
        }
        try { return mapper.writeValueAsString(value); } catch (Exception error) { return "{}"; }
    }

    private String assistantMessage(CopilotRouteResult result) {
        if (result.isRequiresClarification()) return result.getClarificationQuestion() == null ? "请明确上下文。" : result.getClarificationQuestion();
        if (result.getResolutionStatus() == CopilotResolutionStatus.UNSUPPORTED) return "当前请求不属于 FarMap Copilot 支持范围。";
        if (result.getResolutionStatus() == CopilotResolutionStatus.FORBIDDEN) return "当前账号无权访问该上下文，未继续处理。";
        if (result.getIntent() == CopilotIntent.GENERAL_QA) return "已识别为普通问答，正在读取当前页面上下文并调用快速回答模型。";
        if (result.getIntent() == CopilotIntent.ACTION_REQUEST) return "动作请求已解析；下一步仍需人工批准，未直接创建 Operations 任务。";
        if (result.getIntent() == CopilotIntent.PRIORITIES_QUERY) return "已识别为今日优先事项查询，正在读取农场诊断、天气与 Operations 数据。";
        if (result.getIntent() == CopilotIntent.FARM_STATUS_QUERY) return "已识别为农场状态查询，正在汇总地块、天气、诊断和待处理任务。";
        if (result.getIntent() == CopilotIntent.FIELD_STATUS_QUERY) return "已识别为地块状态查询，正在读取地块、天气和近期农情。";
        if (result.getIntent() == CopilotIntent.KNOWLEDGE_QUERY) return "已识别为农业知识检索，正在查询当前知识库并返回来源。";
        if (result.getIntent() == CopilotIntent.HISTORICAL_CASE_QUERY) return "已识别为历史病例检索，将基于现场图片和专家确认索引返回相似案例。";
        if (result.getIntent() == CopilotIntent.DIAGNOSIS_QUERY) return "已识别为诊断查询，正在读取已保存 Diagnosis 与 Evidence。";
        if (result.getIntent() == CopilotIntent.DIAGNOSIS_REQUEST) return "已准备 AI 调查入口；创建 Diagnosis 和 Agent Run 前仍需确认地块。";
        return "请求已完成上下文解析，正在准备可验证的数据结果。";
    }

    private String write(CopilotRouteResult result) {
        try { return mapper.writeValueAsString(result); } catch (Exception error) { throw new CopilotConversationException("CONVERSATION_PERSISTENCE_FAILED", "conversation 结果无法持久化。", 500); }
    }

    private String redact(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]+", "$1[REDACTED]")
                .replaceAll("(?i)(password|passwd|api[_-]?key|jwt|secret)\\s*[:=]\\s*[^\\s,;]+", "$1=[REDACTED]");
    }

    private String normalize(String value) { return value == null || value.isBlank() ? null : value.trim(); }

    public record ConversationHandle(CopilotConversationSnapshot snapshot, CopilotRouteResult duplicateResult) {}
}
