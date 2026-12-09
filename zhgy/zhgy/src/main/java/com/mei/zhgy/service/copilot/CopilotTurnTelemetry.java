package com.mei.zhgy.service.copilot;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Records the observable results of one turn. It never stores prompts or tool arguments. */
final class CopilotTurnTelemetry {
    private static final Pattern SYS_CITE = Pattern.compile("\\[SYS#([^\\]#]+)");
    private static final Pattern USR_CITE = Pattern.compile("\\[USR#([^\\]#]+)");
    private static final Pattern SES_CITE = Pattern.compile("\\[SES#([^\\]#]+)");

    private final long started = System.nanoTime();
    private final Map<String, ToolTiming> toolCalls = new LinkedHashMap<>();
    private final Map<String, String> emittedBlocks = new LinkedHashMap<>();
    private final Map<String, Long> usage = new LinkedHashMap<>();
    private final LinkedHashSet<String> models = new LinkedHashSet<>();
    private final LinkedHashSet<String> sysHitIds = new LinkedHashSet<>();
    private final LinkedHashSet<String> usrHitIds = new LinkedHashSet<>();
    private final LinkedHashSet<String> sessionHitIds = new LinkedHashSet<>();
    private String selectedModel;
    private String executionMode = "BACKEND_DIRECT";
    private String groundingLayer;
    private Long ttftMs;
    private Integer inputTokensEst;
    private Integer outputTokensEst;

    synchronized void mode(String value) { executionMode = value; }

    synchronized void token() {
        if (ttftMs == null) ttftMs = elapsed(started);
    }

    synchronized void source(Object layer) {
        if (layer instanceof String label && !label.isBlank()) groundingLayer = label;
    }

    synchronized void tokenEstimates(Integer inputEst, Integer outputEst) {
        if (inputEst != null && inputEst >= 0) {
            this.inputTokensEst = this.inputTokensEst == null ? inputEst : Math.max(this.inputTokensEst, inputEst);
        }
        if (outputEst != null && outputEst >= 0) {
            this.outputTokensEst = this.outputTokensEst == null ? outputEst : Math.max(this.outputTokensEst, outputEst);
        }
    }

    synchronized void recordToolData(String toolName, boolean isError, Object data) {
        if (isError || data == null || toolName == null) return;
        if (data instanceof Map<?, ?> map) {
            if ("search_session_document".equals(toolName)) {
                collectChunkHits(map.get("chunks"), sessionHitIds, null, null);
            } else if ("search_multimodal_knowledge".equals(toolName) || "search_agricultural_knowledge".equals(toolName)) {
                collectChunkHits(map.get("knowledgeChunks"), null, sysHitIds, usrHitIds);
                collectChunkHits(map.get("chunks"), null, sysHitIds, usrHitIds);
                collectChunkHits(map.get("results"), null, sysHitIds, usrHitIds);
            }
        } else if (data instanceof CopilotKnowledgeBundle bundle && bundle.items() != null) {
            collectChunkHits(bundle.items(), null, sysHitIds, usrHitIds);
        }
    }

    synchronized void recordCitationOrigin(String prefix, String docId) {
        if (prefix == null || docId == null || docId.isBlank()) return;
        String cleanId = docId.trim();
        switch (prefix.toUpperCase(java.util.Locale.ROOT)) {
            case "USR" -> usrHitIds.add(cleanId);
            case "SYS" -> sysHitIds.add(cleanId);
            case "SES" -> sessionHitIds.add(cleanId);
            default -> { }
        }
    }

    synchronized void recordAnswerMetrics(String answer) {
        if (answer == null || answer.isBlank()) return;
        int estOut = CopilotContextAssembler.estimateTokens(answer);
        if (this.outputTokensEst == null || estOut > this.outputTokensEst) {
            this.outputTokensEst = estOut;
        }
        Matcher mSys = SYS_CITE.matcher(answer);
        while (mSys.find()) sysHitIds.add(mSys.group(1));
        Matcher mUsr = USR_CITE.matcher(answer);
        while (mUsr.find()) usrHitIds.add(mUsr.group(1));
        Matcher mSes = SES_CITE.matcher(answer);
        while (mSes.find()) sessionHitIds.add(mSes.group(1));
    }

    private void collectChunkHits(Object rawChunks, LinkedHashSet<String> forcedBucket,
                                  LinkedHashSet<String> sysBucket, LinkedHashSet<String> usrBucket) {
        if (!(rawChunks instanceof Collection<?> chunks)) return;
        int idx = 0;
        for (Object obj : chunks) {
            idx++;
            if (!(obj instanceof Map<?, ?> row)) continue;
            String id = row.get("chunkId") != null ? String.valueOf(row.get("chunkId"))
                    : row.get("documentId") != null ? String.valueOf(row.get("documentId")) + "#" + idx
                    : "hit-" + idx;
            if (forcedBucket != null) {
                forcedBucket.add(id);
                continue;
            }
            String origin = row.get("origin") == null ? "" : String.valueOf(row.get("origin"));
            String cite = row.get("citationTag") == null ? "" : String.valueOf(row.get("citationTag"));
            if ("USER_OVERLAY".equalsIgnoreCase(origin) || cite.startsWith("[USR#")) {
                if (usrBucket != null) usrBucket.add(id);
            } else {
                if (sysBucket != null) sysBucket.add(id);
            }
        }
    }

    synchronized void model(Object name, Map<?, ?> counts) {
        if (name instanceof String label && label.matches("[A-Za-z0-9_.:/-]{1,180}")) {
            selectedModel = label;
            models.add(label);
        }
        if (counts == null) return;
        for (String key : List.of("inputTokens", "outputTokens", "cacheReadTokens")) {
            if (counts.get(key) instanceof Number count && count.longValue() >= 0) {
                usage.merge(key, count.longValue(), Long::sum);
            }
        }
    }

    synchronized void event(Map<String, Object> event) {
        Object kind = event.get("type");
        if ("message_end".equals(kind)) {
            model(event.get("selectedModel"), event.get("usage") instanceof Map<?, ?> counts ? counts : null);
            return;
        }
        if (!(event.get("toolName") instanceof String name)) return;
        String id = event.get("toolCallId") instanceof String callId ? callId : name;
        if ("tool_execution_start".equals(kind) && toolCalls.size() < 100) {
            ToolTiming created = toolCalls.computeIfAbsent(id, k -> new ToolTiming(id, name));
            if (event.get("summary") instanceof String s && !s.isBlank()) created.summary = s.trim();
        } else if ("tool_execution_end".equals(kind)) {
            ToolTiming call = toolCalls.get(id);
            if (call != null) {
                boolean isEmptyResult = Boolean.TRUE.equals(event.get("empty"));
                String errCode = event.get("errorCode") instanceof String ec && !ec.isBlank() ? ec.trim() : null;
                boolean hardError = Boolean.TRUE.equals(event.get("isError")) && (!isEmptyResult || errCode != null);
                if (call.duration == null) {
                    call.duration = elapsed(call.started);
                    // Empty retrieval results are valid completed executions, never counted as toolCallsFailed.
                    call.status = hardError ? "failed" : "completed";
                }
                if (isEmptyResult) call.empty = true;
                if (event.get("hitCount") instanceof Number hc && hc.intValue() >= 0) {
                    call.hitCount = hc.intValue();
                }
                if (errCode != null) call.errorCode = errCode;
                if (event.get("summary") instanceof String s && !s.isBlank()) call.summary = s.trim();
            }
        }
    }

    synchronized void block(Map<String, Object> block) {
        if (block.get("blockId") instanceof String id && block.get("componentType") instanceof String type) {
            emittedBlocks.putIfAbsent(id + ":" + type, type);
        }
    }

    synchronized Map<String, Object> snapshot(String traceId) {
        long latency = elapsed(started);
        int toolSuccess = 0;
        int toolFailed = 0;
        for (ToolTiming call : toolCalls.values()) {
            if ("completed".equals(call.status) || "done".equals(call.status)) toolSuccess++;
            else if ("failed".equals(call.status)) toolFailed++;
        }
        Long reportedIn = usage.get("inputTokens");
        Long reportedOut = usage.get("outputTokens");
        Map<String, Object> docHits = new LinkedHashMap<>();
        docHits.put("sys", sysHitIds.size());
        docHits.put("usr", usrHitIds.size());
        docHits.put("session", sessionHitIds.size());
        docHits.put("total", sysHitIds.size() + usrHitIds.size() + sessionHitIds.size());

        var record = new LinkedHashMap<String, Object>();
        record.put("traceId", traceId);
        record.put("executionMode", executionMode);
        record.put("selectedModel", selectedModel);
        record.put("modelsUsed", List.copyOf(models));
        record.put("ttftMs", ttftMs);
        record.put("latencyMs", latency);
        record.put("totalLatencyMs", latency);
        record.put("inputTokensEst", inputTokensEst != null ? inputTokensEst : (reportedIn != null ? reportedIn.intValue() : 0));
        record.put("outputTokensEst", outputTokensEst != null ? outputTokensEst : (reportedOut != null ? reportedOut.intValue() : 0));
        for (String key : List.of("inputTokens", "outputTokens", "cacheReadTokens")) record.put(key, usage.get(key));
        record.put("toolCalls", toolCalls.values().stream().map(ToolTiming::snapshot).toList());
        record.put("toolCallCount", toolCalls.size());
        record.put("toolSuccessCount", toolSuccess);
        record.put("toolFailureCount", toolFailed);
        record.put("docHits", docHits);
        record.put("emittedBlocks", List.copyOf(emittedBlocks.values()));
        record.put("groundingLayer", groundingLayer);
        return record;
    }

    private static long elapsed(long since) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since);
    }

    private static final class ToolTiming {
        final long started = System.nanoTime();
        final String toolCallId;
        final String name;
        Long duration;
        String status = "incomplete";
        String summary;
        Boolean empty;
        Integer hitCount;
        String errorCode;

        private ToolTiming(String toolCallId, String name) {
            this.toolCallId = toolCallId;
            this.name = name;
        }

        Map<String, Object> snapshot() {
            var map = new LinkedHashMap<String, Object>();
            map.put("toolCallId", toolCallId);
            map.put("name", name);
            map.put("latencyMs", duration == null ? elapsed(started) : duration);
            map.put("status", status);
            if (Boolean.TRUE.equals(empty)) map.put("empty", true);
            if (hitCount != null) map.put("hitCount", hitCount);
            if (errorCode != null) map.put("errorCode", errorCode);
            if (summary != null && !summary.isBlank()) map.put("summary", summary);
            return map;
        }
    }
}
