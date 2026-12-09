package com.mei.zhgy.service.copilot;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.*;

/**
 * Unified Tool Response Payload Budgeter (P0 #1):
 * Guarantees that EVERY knowledge / ontology / multimodal search tool reply stays strictly
 * under 17,000 serialized characters (well below PiAgentRuntime's MAX_TOOL_TEXT = 30,000),
 * preventing `TOOL_RESULT_TOO_LARGE` failures while preserving the highest-relevance chunks,
 * line-aligned table headers/rows, top-weighted Overlay KG triples, and page hints.
 */
public final class ToolPayloadBudgeter {
    public static final int MAX_TOOL_PAYLOAD_CHARS = 17_000;
    public static final int MAX_CHUNK_CONTENT_CHARS = 1_100;
    public static final int MAX_MEDIA_DESC_CHARS = 320;
    public static final int MAX_MEDIA_STRUCT_CHARS = 500;
    public static final int MAX_OVERLAY_KG_ITEMS = 7;

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    private ToolPayloadBudgeter() {}

    /**
     * Compacts a `search_multimodal_knowledge` response strictly within MAX_TOOL_PAYLOAD_CHARS.
     * Preserves top-ranked chunks, truncates wide tables by line boundary, deduplicates nested
     * linkedMedia objects into IDs, caps overlayKgExpansion to 6-8 top-weighted triples, and
     * attaches `truncated`, `omittedChunks`, `availablePages`, and `truncationHint`.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> budgetMultimodalKnowledge(Map<String, Object> raw) {
        if (raw == null) return Map.of("status", "EMPTY", "chunks", List.of());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", raw.getOrDefault("status", "OK"));
        if (raw.get("userMessage") != null) out.put("userMessage", raw.get("userMessage"));
        if (raw.get("recognition") != null) out.put("recognition", raw.get("recognition"));
        List<?> conflicts = asList(raw.get("conflicts"));
        out.put("conflicts", conflicts.size() > 6 ? new ArrayList<>(conflicts.subList(0, 6)) : conflicts);

        int usedChars = jsonLength(out) + 500; // reserve envelope & hints
        boolean truncated = false;
        int omittedChunks = 0;
        TreeSet<Integer> availablePages = new TreeSet<>();

        // 1. Compact overlayKgExpansion first (high signal, capped at top 6-7 by weight)
        List<?> rawKg = asList(raw.get("overlayKgExpansion"));
        List<Map<String, Object>> sortedKg = new ArrayList<>();
        for (Object obj : rawKg) {
            if (obj instanceof Map<?, ?> m) {
                Map<String, Object> copy = new LinkedHashMap<>();
                copy.put("fromLabel", m.get("fromLabel"));
                copy.put("relation", m.get("relation"));
                copy.put("toLabel", m.get("toLabel"));
                if (m.get("weight") != null) copy.put("weight", m.get("weight"));
                if (m.get("excerpt") != null) copy.put("excerpt", trimText(String.valueOf(m.get("excerpt")), 110));
                copy.put("scope", m.get("scope") != null ? m.get("scope") : "USER_OVERLAY");
                sortedKg.add(copy);
            }
        }
        sortedKg.sort((a, b) -> Integer.compare(intVal(b.get("weight"), 1), intVal(a.get("weight"), 1)));
        List<Map<String, Object>> keptKg = new ArrayList<>();
        for (Map<String, Object> k : sortedKg) {
            if (keptKg.size() >= MAX_OVERLAY_KG_ITEMS) { truncated = true; break; }
            int len = jsonLength(k);
            if (usedChars + len > MAX_TOOL_PAYLOAD_CHARS - 9_000) { truncated = true; break; }
            keptKg.add(k);
            usedChars += len;
        }
        if (sortedKg.size() > keptKg.size()) truncated = true;

        // 2. Compact knowledge chunks (highest relevance first, line-aligned table truncation)
        List<?> rawChunks = asList(raw.get("knowledgeChunks"));
        if (rawChunks.isEmpty()) rawChunks = asList(raw.get("chunks"));
        List<Map<String, Object>> keptChunks = new ArrayList<>();
        int chunkBudgetCeiling = MAX_TOOL_PAYLOAD_CHARS - 3_800; // leave room for compact media cards
        for (Object obj : rawChunks) {
            if (!(obj instanceof Map<?, ?> ch)) continue;
            int pageNum = intVal(ch.get("pageNum"), 0);
            if (pageNum > 0) availablePages.add(pageNum);

            Map<String, Object> compact = new LinkedHashMap<>();
            copyIfPresent(ch, compact, "chunkId");
            copyIfPresent(ch, compact, "documentId");
            copyIfPresent(ch, compact, "documentTitle");
            copyIfPresent(ch, compact, "sourceName");
            copyIfPresent(ch, compact, "origin");
            copyIfPresent(ch, compact, "citationTag");
            copyIfPresent(ch, compact, "unitType");
            copyIfPresent(ch, compact, "mediaId");
            copyIfPresent(ch, compact, "score");
            if (pageNum > 0) compact.put("pageNum", pageNum);

            String content = ch.get("content") == null ? "" : String.valueOf(ch.get("content")).trim();
            TruncatedText bounded = truncateLineAware(content, MAX_CHUNK_CONTENT_CHARS);
            compact.put("content", bounded.text());
            if (bounded.truncated()) {
                compact.put("chunkTruncated", true);
                truncated = true;
            }
            // Replace full nested linkedMedia blobs with compact IDs (details live in userDocMedia)
            if (ch.get("linkedMedia") instanceof List<?> lm && !lm.isEmpty()) {
                List<String> ids = new ArrayList<>();
                for (Object m : lm) {
                    if (m instanceof Map<?, ?> mm && mm.get("mediaId") != null) {
                        ids.add(String.valueOf(mm.get("mediaId")));
                    }
                }
                if (!ids.isEmpty()) compact.put("linkedMediaIds", ids);
            }

            int len = jsonLength(compact);
            if (!keptChunks.isEmpty() && usedChars + len > chunkBudgetCeiling) {
                truncated = true;
                omittedChunks++;
                continue;
            }
            keptChunks.add(compact);
            usedChars += len;
        }

        // 3. Compact userDocMedia (up to 4 cards) & referenceImages (up to 4 cards)
        List<Map<String, Object>> keptUserMedia = new ArrayList<>();
        for (Object obj : asList(raw.get("userDocMedia"))) {
            if (keptUserMedia.size() >= 4) { truncated = true; break; }
            if (!(obj instanceof Map<?, ?> m)) continue;
            int pageNum = intVal(m.get("pageNum"), 0);
            if (pageNum > 0) availablePages.add(pageNum);
            Map<String, Object> cm = compactMediaCard(m);
            int len = jsonLength(cm);
            if (usedChars + len > MAX_TOOL_PAYLOAD_CHARS - 1_400) { truncated = true; break; }
            keptUserMedia.add(cm);
            usedChars += len;
        }

        List<Map<String, Object>> keptRefImages = new ArrayList<>();
        for (Object obj : asList(raw.get("referenceImages"))) {
            if (keptRefImages.size() >= 4) break;
            if (!(obj instanceof Map<?, ?> m)) continue;
            Map<String, Object> cm = compactReferenceImage(m);
            int len = jsonLength(cm);
            if (usedChars + len > MAX_TOOL_PAYLOAD_CHARS) { truncated = true; break; }
            keptRefImages.add(cm);
            usedChars += len;
        }

        int hitCount = keptChunks.size() + keptUserMedia.size();
        out.put("chunks", keptChunks);
        out.put("referenceImages", keptRefImages);
        out.put("userDocMedia", keptUserMedia);
        out.put("overlayKgExpansion", keptKg);
        out.put("hitCount", hitCount);
        out.put("empty", hitCount == 0);
        out.put("truncated", truncated);
        if (omittedChunks > 0) out.put("omittedChunks", omittedChunks);
        if (!availablePages.isEmpty()) out.put("availablePages", new ArrayList<>(availablePages));
        if (truncated) {
            out.put("truncationHint", "检索结果已按相关性裁剪至安全体积（≤17,000字符）；如需某页完整表格或药剂细目，请用更精确的药剂名/页码收窄查询，或对指定 mediaId 调用 inspect_document_media。");
        }
        return out;
    }

    /**
     * Compacts a `query_agronomy_ontology` tool payload (keeping full rich graph in `uiBlock`,
     * while capping the LLM-facing JSON strictly under MAX_TOOL_PAYLOAD_CHARS).
     */
    public static Map<String, Object> budgetOntologyResponse(
            String queryEntity,
            List<Map<String, Object>> graphNodes,
            List<Map<String, Object>> relations,
            boolean uiBlockEmitted) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", (graphNodes == null || graphNodes.isEmpty()) ? "EMPTY" : "READY");
        out.put("queryEntity", queryEntity == null ? "" : queryEntity);
        out.put("uiBlockEmitted", uiBlockEmitted);

        int usedChars = jsonLength(out) + 450;
        boolean truncated = false;

        // Sort relations so USER_OVERLAY & higher-weight triples are prioritized; cap at 8
        List<Map<String, Object>> relPool = relations == null ? List.of() : new ArrayList<>(relations);
        relPool.sort((a, b) -> {
            int scopeCmp = Boolean.compare("USER_OVERLAY".equals(b.get("scope")), "USER_OVERLAY".equals(a.get("scope")));
            if (scopeCmp != 0) return scopeCmp;
            return Integer.compare(intVal(b.get("weight"), 1), intVal(a.get("weight"), 1));
        });
        List<Map<String, Object>> keptRels = new ArrayList<>();
        for (Map<String, Object> r : relPool) {
            if (keptRels.size() >= 8) { truncated = true; break; }
            int len = jsonLength(r);
            if (usedChars + len > MAX_TOOL_PAYLOAD_CHARS - 8_000) { truncated = true; break; }
            keptRels.add(r);
            usedChars += len;
        }

        List<Map<String, Object>> keptNodes = new ArrayList<>();
        List<String> matchedLabels = new ArrayList<>();
        int omittedNodes = 0;
        for (Map<String, Object> n : (graphNodes == null ? List.<Map<String, Object>>of() : graphNodes)) {
            if (Boolean.TRUE.equals(n.get("matched")) && n.get("label") != null) {
                matchedLabels.add(String.valueOf(n.get("label")));
            }
            Map<String, Object> cn = new LinkedHashMap<>();
            copyIfPresent(n, cn, "id");
            copyIfPresent(n, cn, "label");
            copyIfPresent(n, cn, "category");
            copyIfPresent(n, cn, "scope");
            copyIfPresent(n, cn, "chunkCount");
            copyIfPresent(n, cn, "matched");
            if (n.get("summary") != null) cn.put("summary", trimText(String.valueOf(n.get("summary")), 140));
            if (n.get("excerpt") != null) cn.put("excerpt", trimText(String.valueOf(n.get("excerpt")), 200));
            if (n.get("overlayExcerpt") != null) cn.put("overlayExcerpt", trimText(String.valueOf(n.get("overlayExcerpt")), 200));
            if (n.get("sourceDocuments") instanceof List<?> docs && !docs.isEmpty()) {
                cn.put("sourceDocuments", docs.size() > 3 ? docs.subList(0, 3) : docs);
            }
            if (n.get("overlaySourceDocuments") instanceof List<?> odocs && !odocs.isEmpty()) {
                cn.put("overlaySourceDocuments", odocs.size() > 3 ? odocs.subList(0, 3) : odocs);
            }
            // Keep compact media IDs + caption instead of full signed URL + lengthy description blobs
            if (n.get("overlayMedia") instanceof List<?> om && !om.isEmpty()) {
                List<Map<String, Object>> compactMedia = new ArrayList<>();
                for (Object item : om) {
                    if (compactMedia.size() >= 3) { truncated = true; break; }
                    if (item instanceof Map<?, ?> mm) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        copyIfPresent(mm, m, "mediaId");
                        copyIfPresent(mm, m, "docTitle");
                        copyIfPresent(mm, m, "mediaType");
                        copyIfPresent(mm, m, "pageNum");
                        if (mm.get("caption") != null) m.put("caption", trimText(String.valueOf(mm.get("caption")), 80));
                        compactMedia.add(m);
                    }
                }
                if (!compactMedia.isEmpty()) cn.put("overlayMedia", compactMedia);
            }
            int len = jsonLength(cn);
            if (!keptNodes.isEmpty() && usedChars + len > MAX_TOOL_PAYLOAD_CHARS) {
                truncated = true;
                omittedNodes++;
                continue;
            }
            keptNodes.add(cn);
            usedChars += len;
        }

        int hitCount = keptNodes.size() + keptRels.size();
        out.put("matchedEntities", matchedLabels.size() > 8 ? matchedLabels.subList(0, 8) : matchedLabels);
        out.put("graphNodes", keptNodes);
        out.put("relations", keptRels);
        out.put("hitCount", hitCount);
        out.put("empty", hitCount == 0);
        out.put("truncated", truncated);
        if (omittedNodes > 0) out.put("omittedNodes", omittedNodes);
        if (truncated) {
            out.put("truncationHint", "图谱文本摘要已精简至安全体积（≤17,000字符），完整交互式图谱已通过卡片渲染；如需具体实体药剂细节请调用 search_multimodal_knowledge。");
        }
        return out;
    }

    /**
     * Compacts a `search_agricultural_knowledge` (`CopilotKnowledgeBundle`) so individual
     * chunks/structured rows never exceed MAX_TOOL_PAYLOAD_CHARS.
     */
    public static CopilotKnowledgeBundle budgetKnowledgeBundle(CopilotKnowledgeBundle bundle) {
        if (bundle == null || bundle.items() == null || bundle.items().isEmpty()) return bundle;
        List<Map<String, Object>> kept = new ArrayList<>();
        int usedChars = 300;
        for (Map<String, Object> item : bundle.items()) {
            if (item == null) continue;
            Map<String, Object> copy = new LinkedHashMap<>(item);
            if (copy.get("content") instanceof String content) {
                TruncatedText t = truncateLineAware(content, MAX_CHUNK_CONTENT_CHARS);
                copy.put("content", t.text());
                if (t.truncated()) copy.put("chunkTruncated", true);
            }
            int len = jsonLength(copy);
            if (!kept.isEmpty() && usedChars + len > MAX_TOOL_PAYLOAD_CHARS) {
                break;
            }
            kept.add(copy);
            usedChars += len;
        }
        return new CopilotKnowledgeBundle(bundle.status(), kept);
    }

    /**
     * Line-aware truncation: cuts cleanly at a line break when truncating Markdown tables or
     * structured paragraphs so table headers and completed rows remain valid.
     */
    public static TruncatedText truncateLineAware(String text, int maxChars) {
        if (text == null) return new TruncatedText("", false);
        String trimmed = text.trim();
        if (trimmed.length() <= maxChars) return new TruncatedText(trimmed, false);

        String[] lines = trimmed.split("\\r?\\n");
        if (lines.length >= 3) {
            StringBuilder sb = new StringBuilder();
            for (String line : lines) {
                if (sb.length() > 0 && sb.length() + line.length() + 1 > maxChars - 24) {
                    sb.append("\n…[后续行已截断，请按关键词/页码细查]");
                    return new TruncatedText(sb.toString(), true);
                }
                if (sb.length() > 0) sb.append('\n');
                if (line.length() > maxChars - 30) {
                    sb.append(line, 0, maxChars - 30).append("…[已截断]");
                    return new TruncatedText(sb.toString(), true);
                }
                sb.append(line);
            }
        }
        return new TruncatedText(trimmed.substring(0, Math.max(0, maxChars - 16)) + "…[段落已截断]", true);
    }

    private static Map<String, Object> compactMediaCard(Map<?, ?> m) {
        Map<String, Object> cm = new LinkedHashMap<>();
        copyIfPresent(m, cm, "mediaId");
        copyIfPresent(m, cm, "docId");
        copyIfPresent(m, cm, "docTitle");
        copyIfPresent(m, cm, "imageOrigin");
        copyIfPresent(m, cm, "mediaType");
        copyIfPresent(m, cm, "pageNum");
        copyIfPresent(m, cm, "labelCn");
        copyIfPresent(m, cm, "sourceLabel");
        copyIfPresent(m, cm, "score");
        if (m.get("captionText") != null) cm.put("captionText", trimText(String.valueOf(m.get("captionText")), 120));
        if (m.get("detailedDescription") != null) cm.put("detailedDescription", trimText(String.valueOf(m.get("detailedDescription")), MAX_MEDIA_DESC_CHARS));
        if (m.get("structuredDataJson") != null) cm.put("structuredDataJson", trimText(String.valueOf(m.get("structuredDataJson")), MAX_MEDIA_STRUCT_CHARS));
        return cm;
    }

    private static Map<String, Object> compactReferenceImage(Map<?, ?> m) {
        Map<String, Object> cm = new LinkedHashMap<>();
        copyIfPresent(m, cm, "refId");
        copyIfPresent(m, cm, "mediaId");
        copyIfPresent(m, cm, "imageOrigin");
        copyIfPresent(m, cm, "labelCn");
        copyIfPresent(m, cm, "sourceLabel");
        copyIfPresent(m, cm, "diseaseKey");
        copyIfPresent(m, cm, "stageCode");
        copyIfPresent(m, cm, "pageNum");
        copyIfPresent(m, cm, "score");
        if (m.get("detailedDescription") != null) cm.put("detailedDescription", trimText(String.valueOf(m.get("detailedDescription")), 200));
        return cm;
    }

    private static void copyIfPresent(Map<?, ?> src, Map<String, Object> dst, String key) {
        Object val = src.get(key);
        if (val != null) dst.put(key, val);
    }

    private static List<?> asList(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }

    private static int intVal(Object val, int fallback) {
        if (val instanceof Number n) return n.intValue();
        if (val == null) return fallback;
        try { return Integer.parseInt(String.valueOf(val)); } catch (Exception ex) { return fallback; }
    }

    private static String trimText(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, Math.max(0, max - 1)) + "…";
    }

    public static int jsonLength(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj).length();
        } catch (Exception ex) {
            return 1024;
        }
    }

    public record TruncatedText(String text, boolean truncated) {}
}
