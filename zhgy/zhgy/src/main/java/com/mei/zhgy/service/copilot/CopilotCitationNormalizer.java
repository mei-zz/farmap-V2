package com.mei.zhgy.service.copilot;

import com.mei.zhgy.service.agent.pi.PiAgentRuntime;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Streaming-safe and final-pass citation normalizer (Round-4 P1):
 * Converts any raw internal provenance tags leaked into assistant prose — such as
 * `[USR#doc-6f21c53a86674085a2be#doc-6f21c53a86674085a2be-d-21]`, `[SYS#doc#chunk]`,
 * `[SES#doc#chunk]`, `[DOC#doc#chunk]`, or comma/semicolon-grouped variants like
 * `[USR#doc1#c1, SYS#doc2#c2]` — into clean incremental `[n]` markers bound to
 * `AgriculturalEvidenceLedger` and right-side citation cards (`knowledge.evidence`).
 */
public final class CopilotCitationNormalizer {
    private static final int MAX_PENDING_BRACKET_CHARS = 240;

    // Matches a single bracket block containing one or more internal tags separated by comma/semicolon/顿号/whitespace.
    private static final Pattern INTERNAL_BRACKET_GROUP = Pattern.compile(
            "\\[\\s*(?:(?:USR|SYS|SES|DOC)#[^\\],;；、\\s]+)(?:\\s*[,;；、]\\s*(?:USR|SYS|SES|DOC)#[^\\],;；、\\s]+)*\\s*\\]",
            Pattern.CASE_INSENSITIVE
    );

    // Extracts each individual PREFIX#docId(#chunkId) item inside a matched bracket group.
    private static final Pattern SINGLE_INTERNAL_TAG = Pattern.compile(
            "(USR|SYS|SES|DOC)#([^\\]#\\s,;；、]+)(?:#([^\\]\\s,;；、]+))?",
            Pattern.CASE_INSENSITIVE
    );

    private final AgriculturalEvidenceLedger ledger;
    private final Map<String, DocMetadata> docCatalog = new LinkedHashMap<>();
    private final Consumer<PiAgentRuntime.ToolCitation> onNewCitation;
    private final BiConsumer<String, String> onOriginHit;
    private final StringBuilder pending = new StringBuilder();

    public record DocMetadata(String docId, String title, String track, Integer pageNum) {}

    public CopilotCitationNormalizer(AgriculturalEvidenceLedger ledger) {
        this(ledger, null, null);
    }

    public CopilotCitationNormalizer(
            AgriculturalEvidenceLedger ledger,
            Consumer<PiAgentRuntime.ToolCitation> onNewCitation,
            BiConsumer<String, String> onOriginHit) {
        this.ledger = ledger == null ? new AgriculturalEvidenceLedger() : ledger;
        this.onNewCitation = onNewCitation;
        this.onOriginHit = onOriginHit;
    }

    /** Seeds known user overlay / session document titles so synthesized cards carry readable titles. */
    public synchronized void registerDocumentSummaries(Collection<Map<String, Object>> summaries, String defaultTrack) {
        if (summaries == null) return;
        for (Map<String, Object> row : summaries) {
            if (row == null) continue;
            String docId = firstNonBlank(row.get("docId"), row.get("documentId"));
            if (docId == null) continue;
            String title = firstNonBlank(row.get("fileName"), row.get("documentTitle"), row.get("title"));
            String track = firstNonBlank(row.get("track"), row.get("scope"), defaultTrack);
            docCatalog.putIfAbsent(docId, new DocMetadata(docId, title != null ? title : docId, track, null));
        }
    }

    /** Registers chunk-level metadata from a tool result so later tags resolve to exact title & page. */
    public synchronized void registerChunkMetadata(String docId, String title, String origin, Integer pageNum) {
        if (docId == null || docId.isBlank()) return;
        String cleanId = docId.trim();
        DocMetadata prev = docCatalog.get(cleanId);
        String resolvedTitle = (title != null && !title.isBlank())
                ? title.trim()
                : (prev != null ? prev.title() : cleanId);
        String resolvedTrack = (origin != null && !origin.isBlank())
                ? origin.trim()
                : (prev != null ? prev.track() : "USER_OVERLAY");
        docCatalog.put(cleanId, new DocMetadata(cleanId, resolvedTitle, resolvedTrack, pageNum));
    }

    /**
     * Streaming filter: passes normal text through immediately with zero added latency,
     * buffering only an incomplete `[USR#...` / `[SYS#...` / `[SES#...` / `[DOC#...` bracket token
     * until its closing `]` arrives.
     */
    public synchronized String processDelta(String delta) {
        if (delta == null || delta.isEmpty()) return "";
        String input;
        if (pending.length() > 0) {
            pending.append(delta);
            input = pending.toString();
            pending.setLength(0);
        } else {
            input = delta;
        }

        StringBuilder out = new StringBuilder(input.length());
        int pos = 0;
        while (pos < input.length()) {
            int open = input.indexOf('[', pos);
            if (open < 0) {
                out.append(input, pos, input.length());
                break;
            }
            if (open > pos) {
                out.append(input, pos, open);
            }
            int close = input.indexOf(']', open + 1);
            if (close >= 0) {
                String token = input.substring(open, close + 1);
                out.append(normalizeBracketToken(token));
                pos = close + 1;
            } else {
                String tail = input.substring(open);
                if (tail.length() <= MAX_PENDING_BRACKET_CHARS && couldBeInternalTagPrefix(tail)) {
                    pending.append(tail);
                } else {
                    out.append(tail);
                }
                break;
            }
        }
        return out.toString();
    }

    /** Drains any trailing buffered partial bracket when the stream completes. */
    public synchronized String flush() {
        if (pending.length() == 0) return "";
        String tail = pending.toString();
        pending.setLength(0);
        return normalizeFullText(tail);
    }

    /** Idempotent full-text normalization used for persisted final answers and non-streaming replies. */
    public synchronized String normalizeFullText(String text) {
        if (text == null || text.isEmpty()) return text == null ? "" : text;
        Matcher m = INTERNAL_BRACKET_GROUP.matcher(text);
        if (!m.find()) return text;
        StringBuilder sb = new StringBuilder(text.length());
        int last = 0;
        do {
            sb.append(text, last, m.start());
            sb.append(replaceBracketGroup(m.group()));
            last = m.end();
        } while (m.find());
        sb.append(text, last, text.length());
        return sb.toString();
    }

    private String normalizeBracketToken(String token) {
        if (INTERNAL_BRACKET_GROUP.matcher(token).matches()) {
            return replaceBracketGroup(token);
        }
        return token;
    }

    private String replaceBracketGroup(String bracketGroup) {
        Matcher m = SINGLE_INTERNAL_TAG.matcher(bracketGroup);
        StringBuilder replaced = new StringBuilder();
        boolean matchedAny = false;
        while (m.find()) {
            matchedAny = true;
            String prefix = m.group(1).toUpperCase(Locale.ROOT);
            String docId = m.group(2).trim();
            String chunkId = m.group(3) != null ? m.group(3).trim() : null;
            String canonicalTag = chunkId != null
                    ? "[" + prefix + "#" + docId + "#" + chunkId + "]"
                    : "[" + prefix + "#" + docId + "]";
            if (onOriginHit != null) {
                onOriginHit.accept(prefix, docId);
            }
            AgriculturalEvidenceLedger.Entry entry = resolveOrRegisterEntry(prefix, docId, chunkId, canonicalTag);
            if (entry != null && entry.alias().length() > 1) {
                replaced.append('[').append(entry.alias().substring(1)).append(']');
            }
        }
        return matchedAny && replaced.length() > 0 ? replaced.toString() : bracketGroup;
    }

    private AgriculturalEvidenceLedger.Entry resolveOrRegisterEntry(
            String prefix, String docId, String chunkId, String canonicalTag) {
        AgriculturalEvidenceLedger.Entry existing = ledger.findByExternalTag(canonicalTag);
        if (existing != null) return existing;

        if (chunkId != null && !chunkId.isBlank()) {
            existing = ledger.findByChunkOrReference(chunkId);
            if (existing != null) {
                ledger.registerExternalTag(canonicalTag, existing);
                return existing;
            }
        }
        existing = ledger.findByChunkOrReference(docId);
        if (existing != null) {
            ledger.registerExternalTag(canonicalTag, existing);
            return existing;
        }

        // Synthesize a bound ledger entry and emit a right-side citation card so [n] is always clickable.
        DocMetadata meta = docCatalog.get(docId);
        String sourceName = switch (prefix) {
            case "USR" -> "我的农事文档（叠加层）";
            case "SES" -> "当前会话临时文档";
            case "SYS" -> "系统农艺规范";
            default -> "农艺参考文档";
        };
        String stageLabel = switch (prefix) {
            case "USR" -> "USER_OVERLAY";
            case "SES" -> "SESSION_ONLY";
            case "SYS" -> "SYSTEM";
            default -> "DOCUMENT";
        };
        String title = (meta != null && meta.title() != null && !meta.title().isBlank())
                ? meta.title()
                : sourceName;
        String refKey = (chunkId != null && !chunkId.isBlank()) ? chunkId : docId;
        String snippet = "引自《" + title + "》"
                + (meta != null && meta.pageNum() != null && meta.pageNum() > 0 ? "第 " + meta.pageNum() + " 页" : "")
                + "（" + sourceName + "）";
        String modality = "SES".equals(prefix) ? "search_session_document" : "search_multimodal_knowledge";

        AgriculturalEvidenceLedger.Entry created = ledger.add(refKey, title, snippet, sourceName, modality, null, null);
        if (created == null) return null;
        ledger.registerExternalTag(canonicalTag, created);
        if (onNewCitation != null) {
            int idx = Integer.parseInt(created.alias().substring(1));
            onNewCitation.accept(new PiAgentRuntime.ToolCitation(
                    idx, created.alias(), "knowledge", created.title(), created.source(),
                    stageLabel, created.summary(), null, title, null, null
            ));
        }
        return created;
    }

    /**
     * Returns true ONLY if `tail` (starting with `[`) can still grow into `[USR#...`,
     * `[SYS#...`, `[SES#...`, or `[DOC#...`. Normal markdown links or `[1]` fail immediately.
     */
    static boolean couldBeInternalTagPrefix(String tail) {
        if (tail == null || tail.isEmpty() || tail.charAt(0) != '[') return false;
        if (tail.indexOf('\n') >= 0 || tail.indexOf('\r') >= 0) return false;
        String afterBracket = tail.substring(1).stripLeading();
        if (afterBracket.isEmpty()) return true;
        String upper = afterBracket.toUpperCase(Locale.ROOT);
        for (String p : new String[]{"USR#", "SYS#", "SES#", "DOC#"}) {
            if (upper.startsWith(p) || p.startsWith(upper)) return true;
        }
        return false;
    }

    private static String firstNonBlank(Object... candidates) {
        for (Object c : candidates) {
            if (c != null) {
                String s = String.valueOf(c).trim();
                if (!s.isBlank()) return s;
            }
        }
        return null;
    }
}
