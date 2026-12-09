package com.mei.zhgy.service.copilot;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Builds the Token-budgeted working context handed to routing and the Agent harness.
 * Walks newest-to-oldest, preserves complete (USER, ASSISTANT) pairs to eliminate
 * dangling prompts / cross-turn re-answering, and applies gentle head+tail truncation
 * on oversized historical messages.
 */
@Component
public class CopilotContextAssembler {
    public static final int DEFAULT_MAX_RECENT_MESSAGES = 80;
    public static final int DEFAULT_HISTORY_TOKEN_BUDGET = 28_000;
    public static final int DEFAULT_SINGLE_MESSAGE_MAX_TOKENS = 6_000;
    private static final String ELLIPSIS_MARKER = "\n…[中间内容已精简，保留首尾关键结论]…\n";

    private final int maxRecentTurns;
    private final int historyTokenBudget;
    private final int singleMessageMaxTokens;
    private final CopilotLongTermMemoryService longTermMemory;

    @Autowired
    public CopilotContextAssembler(
            @Value("${farmap.copilot.memory.max-recent-turns:${FARMAP_COPILOT_MEMORY_MAX_RECENT_TURNS:80}}") int maxRecentTurns,
            @Value("${farmap.copilot.memory.history-token-budget:${FARMAP_COPILOT_HISTORY_TOKEN_BUDGET:28000}}") int historyTokenBudget,
            @Value("${farmap.copilot.memory.single-message-max-tokens:${FARMAP_COPILOT_SINGLE_MSG_MAX_TOKENS:6000}}") int singleMessageMaxTokens,
            @Autowired(required = false) CopilotLongTermMemoryService longTermMemory) {
        this.maxRecentTurns = Math.max(1, Math.min(maxRecentTurns, 120));
        this.historyTokenBudget = Math.max(500, Math.min(historyTokenBudget, 64_000));
        this.singleMessageMaxTokens = Math.max(400, Math.min(singleMessageMaxTokens, 16_000));
        this.longTermMemory = longTermMemory;
    }

    public CopilotContextAssembler(int maxRecentTurns, int historyTokenBudget) {
        this(maxRecentTurns, historyTokenBudget, DEFAULT_SINGLE_MESSAGE_MAX_TOKENS, null);
    }

    public CopilotContextAssembler(int maxRecentTurns, int historyTokenBudget, int singleMessageMaxTokens) {
        this(maxRecentTurns, historyTokenBudget, singleMessageMaxTokens, null);
    }

    /**
     * Unified token estimator matching pi-runtime/worker.mjs:
     * ASCII (< 0x80) = 0.3 tokens, CJK / non-ASCII = 1.0 token.
     */
    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        double tokens = 0.0;
        for (int i = 0; i < text.length(); i++) {
            tokens += text.charAt(i) < 0x80 ? 0.3 : 1.0;
        }
        return (int) Math.ceil(tokens);
    }

    public static int estimateVisibleTokens(List<CopilotConversationTurn> turns) {
        if (turns == null || turns.isEmpty()) return 0;
        int total = 0;
        for (CopilotConversationTurn turn : turns) {
            if (CopilotConversationTurnPolicy.isVisibleConversationTurn(turn)) {
                total += estimateTokens(turn.getMessage());
            }
        }
        return total;
    }

    /** Gently truncates an oversized historical message while preserving opening context and closing conclusions. */
    public static String truncateMessageToTokenBudget(String text, int maxTokens) {
        if (text == null) return "";
        if (maxTokens <= 0 || estimateTokens(text) <= maxTokens) return text;
        int markerTokens = estimateTokens(ELLIPSIS_MARKER);
        int usable = Math.max(20, maxTokens - markerTokens);
        int headBudget = (int) Math.floor(usable * 0.65);
        int tailBudget = Math.max(10, usable - headBudget);

        int headEnd = prefixLengthForTokens(text, headBudget);
        int tailStart = suffixStartForTokens(text, tailBudget, headEnd);
        if (tailStart <= headEnd) return text;
        return text.substring(0, headEnd).stripTrailing() + ELLIPSIS_MARKER + text.substring(tailStart).stripLeading();
    }

    private static int prefixLengthForTokens(String text, int tokenBudget) {
        double acc = 0.0;
        int i = 0;
        while (i < text.length()) {
            double w = text.charAt(i) < 0x80 ? 0.3 : 1.0;
            if (acc + w > tokenBudget) break;
            acc += w;
            i++;
        }
        return Math.max(1, i);
    }

    private static int suffixStartForTokens(String text, int tokenBudget, int minStart) {
        double acc = 0.0;
        int i = text.length() - 1;
        while (i >= minStart) {
            double w = text.charAt(i) < 0x80 ? 0.3 : 1.0;
            if (acc + w > tokenBudget) break;
            acc += w;
            i--;
        }
        return Math.min(text.length(), i + 1);
    }

    public AssembledContext assemble(CopilotConversationSnapshot snapshot, CopilotPageContext pageContext) {
        return assemble(snapshot, pageContext, true);
    }

    AssembledContext assemble(CopilotConversationSnapshot snapshot, CopilotPageContext pageContext, boolean includePreferences) {
        List<CopilotConversationTurn> source = snapshot.getRecentTurns() == null ? List.of() : snapshot.getRecentTurns().stream()
                .filter(CopilotConversationTurnPolicy::isVisibleConversationTurn)
                .toList();
        int from = Math.max(0, source.size() - maxRecentTurns);
        List<CopilotConversationTurn> window = source.subList(from, source.size());
        boolean hasAnyAssistant = window.stream().anyMatch(t -> "ASSISTANT".equalsIgnoreCase(t.getRole()));

        // Group into atomic units: complete (USER, ASSISTANT) pairs, trailing active USER, or standalone ASSISTANT.
        // When ASSISTANT replies exist, drop older orphaned USER prompts (from aborted turns) to prevent cross-turn re-answering.
        List<List<CopilotConversationTurn>> units = new ArrayList<>();
        for (int i = 0; i < window.size(); ) {
            CopilotConversationTurn cur = window.get(i);
            boolean isUser = "USER".equalsIgnoreCase(cur.getRole());
            if (isUser && i + 1 < window.size() && "ASSISTANT".equalsIgnoreCase(window.get(i + 1).getRole())) {
                units.add(List.of(cur, window.get(i + 1)));
                i += 2;
            } else if (isUser) {
                boolean isLast = (i == window.size() - 1);
                if (!hasAnyAssistant || isLast) {
                    units.add(List.of(cur));
                }
                i++;
            } else {
                units.add(List.of(cur));
                i++;
            }
        }

        // Reverse-order packing: preserve newest turns first up to historyTokenBudget without splitting pairs.
        int perMsgCap = Math.min(singleMessageMaxTokens, Math.max(400, historyTokenBudget));
        List<List<CopilotConversationTurn>> keptReverse = new ArrayList<>();
        int usedTokens = 0;
        for (int u = units.size() - 1; u >= 0; u--) {
            List<CopilotConversationTurn> unit = units.get(u);
            List<CopilotConversationTurn> copiedUnit = new ArrayList<>(unit.size());
            int unitTokens = 0;
            for (CopilotConversationTurn turn : unit) {
                String bounded = truncateMessageToTokenBudget(turn.getMessage(), perMsgCap);
                int tokens = estimateTokens(bounded);
                unitTokens += tokens;
                copiedUnit.add(CopilotConversationTurn.builder()
                        .turnId(turn.getTurnId())
                        .conversationId(turn.getConversationId())
                        .role(turn.getRole())
                        .message(bounded)
                        .intent(turn.getIntent())
                        .traceId(turn.getTraceId())
                        .clientMessageId(turn.getClientMessageId())
                        .resultJson(turn.getResultJson())
                        .responseMetadata(turn.getResponseMetadata())
                        .createdAt(turn.getCreatedAt())
                        .build());
            }
            if (usedTokens + unitTokens > historyTokenBudget && !keptReverse.isEmpty()) {
                break;
            }
            keptReverse.add(copiedUnit);
            usedTokens += unitTokens;
        }

        Collections.reverse(keptReverse);
        List<CopilotConversationTurn> selected = new ArrayList<>();
        for (List<CopilotConversationTurn> unit : keptReverse) {
            selected.addAll(unit);
        }

        CopilotStableContext active = snapshot.getActiveContext() == null ? new CopilotStableContext() : snapshot.getActiveContext().copy();
        List<CopilotMemoryView> longTerm = longTermMemory == null || !includePreferences ? List.of()
                : longTermMemory.retrieve(snapshot.getUserId(), active, pageContext).stream().map(CopilotMemoryView::from).toList();
        return new AssembledContext(active, selected, snapshot.getSummary(), snapshot.getPendingClarification(),
                pageContext, longTerm, maxRecentTurns, historyTokenBudget);
    }

    public int getMaxRecentTurns() { return maxRecentTurns; }
    public int getHistoryTokenBudget() { return historyTokenBudget; }
    public int getSingleMessageMaxTokens() { return singleMessageMaxTokens; }

    public record AssembledContext(CopilotStableContext activeContext,
                                   List<CopilotConversationTurn> recentTurns,
                                   String conversationSummary,
                                   CopilotPendingClarification pendingClarification,
                                   CopilotPageContext currentPageContext,
                                   List<CopilotMemoryView> relevantLongTermMemories,
                                   int maxRecentTurns,
                                   int maxContextChars) {}
}
