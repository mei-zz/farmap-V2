package com.mei.zhgy.service.knowledge;

import com.mei.zhgy.service.docupload.UserOverlayKnowledgeGraphService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;

/**
 * Extracts a fine-grained, zero-hallucination Agronomy Ontology Knowledge Graph
 * (Phenology <-> Pest/Disease <-> Farming Action <-> Formula/Treatment)
 * from immutable system `knowledge_chunks` (scope='SYSTEM', owner_user_id=0),
 * and dynamically overlays user-specific USER_OVERLAY entities, edges, excerpts,
 * and document media links at query time without mutating the system base graph.
 */
@Service
public class AgronomyOntologyGraphService {
    private static final Logger log = LoggerFactory.getLogger(AgronomyOntologyGraphService.class);

    public record CanonicalTerm(String id, String label, String category, List<String> aliases) {}

    private record TermSpec(String id, String label, String category, List<String> aliases) {}

    private static final List<TermSpec> ONTOLOGY_TERMS = List.of(
            // Phenology (物候期 - bilingual CN/EN aliases for cross-language overlay KG recall)
            new TermSpec("onto-pheno-dormancy", "休眠期", "phenology", List.of("休眠期", "dormancy", "dormant", "winter dormant")),
            new TermSpec("onto-pheno-bud", "萌动期", "phenology", List.of("萌动期", "萌芽期", "bud burst", "bud break", "bud swell")),
            new TermSpec("onto-pheno-white", "露白期", "phenology", List.of("露白期", "white bud", "popcorn stage")),
            new TermSpec("onto-pheno-early-bloom", "初花期", "phenology", List.of("初花期", "early bloom", "first bloom")),
            new TermSpec("onto-pheno-full-bloom", "盛花期", "phenology", List.of("盛花期", "full bloom", "blossom", "flowering")),
            new TermSpec("onto-pheno-petal-fall", "谢花期", "phenology", List.of("谢花期", "落花", "petal fall", "shuck split")),
            new TermSpec("onto-pheno-young-fruit", "幼果期", "phenology", List.of("幼果期", "坐果", "young fruit", "fruit set")),
            new TermSpec("onto-pheno-pit", "硬核期", "phenology", List.of("硬核期", "pit hardening", "stone hardening")),
            new TermSpec("onto-pheno-swelling", "果实膨大期", "phenology", List.of("果实膨大期", "膨果期", "fruit enlargement", "fruit swell")),
            new TermSpec("onto-pheno-harvest", "采收期", "phenology", List.of("采收期", "harvest", "pre-harvest", "picking")),
            new TermSpec("onto-pheno-post-harvest", "采后期", "phenology", List.of("采后期", "采后管理", "采后恢复", "post-harvest", "postharvest")),
            new TermSpec("onto-pheno-leaf-fall", "落叶期", "phenology", List.of("落叶期", "leaf fall", "leaf drop")),

            // Diseases & Pests (病虫害 - bilingual CN/EN/Latin aliases)
            new TermSpec("onto-dis-bacterial-spot", "细菌性穿孔病", "disease", List.of("细菌性穿孔病", "穿孔病", "bacterial spot", "bacterial canker", "shot hole", "shot-hole", "xanthomonas", "pseudomonas")),
            new TermSpec("onto-dis-pocket", "李袋果病", "disease", List.of("李袋果病", "袋果病", "pocket plum", "taphrina")),
            new TermSpec("onto-dis-red-spot", "李红点病", "disease", List.of("李红点病", "红点病", "red spot", "polystigma")),
            new TermSpec("onto-dis-rust", "桃褐锈病", "disease", List.of("桃褐锈病", "褐锈病", "锈病", "plum rust", "leaf rust", "tranzschelia")),
            new TermSpec("onto-dis-brown-rot", "褐腐病", "disease", List.of("褐腐病", "brown rot", "monilinia", "blossom blight")),
            new TermSpec("onto-dis-gummosis", "流胶病", "disease", List.of("流胶病", "gummosis", "gum exudation")),
            new TermSpec("onto-dis-anthracnose", "炭疽病", "disease", List.of("炭疽病", "anthracnose", "colletotrichum")),
            new TermSpec("onto-pest-sawfly", "李实蜂", "disease", List.of("李实蜂", "李食蜂", "plum sawfly", "hoplocampa")),
            new TermSpec("onto-pest-borer", "食心虫", "disease", List.of("食心虫", "李小食心虫", "plum fruit moth", "grapholita funebrana", "cydia funebrana", "oriental fruit moth", "fruit borer", "codling moth")),
            new TermSpec("onto-pest-aphid", "蚜虫", "disease", List.of("蚜虫", "aphid", "mealy plum aphid", "leaf-curling plum aphid", "hyalopterus", "brachycaudus")),
            new TermSpec("onto-pest-mite", "红蜘蛛", "disease", List.of("红蜘蛛", "叶螨", "spider mite", "red spider", "panonychus", "tetranychus", "two-spotted mite")),
            new TermSpec("onto-pest-scale", "桑白蚧", "disease", List.of("桑白蚧", "介壳虫", "scale insect", "san jose scale", "white peach scale")),

            // Farming Actions (农事措施 - bilingual CN/EN)
            new TermSpec("onto-act-clean", "冬季清园", "action", List.of("清园", "刮除老翘皮", "winter sanitation", "orchard sanitation", "dormant spray")),
            new TermSpec("onto-act-base-fert", "采后施基肥", "action", List.of("施基肥", "秋施基肥", "基肥", "base fertilizer", "basal fertilization", "autumn fertilizer")),
            new TermSpec("onto-act-deep-plow", "深翻改土", "action", List.of("深翻土壤", "深翻改土", "深翻", "deep plowing", "subsoiling", "soil tillage")),
            new TermSpec("onto-act-prune", "合理修剪", "action", List.of("合理修剪", "冬季修剪", "疏枝", "拉枝", "pruning", "winter pruning", "summer pruning", "canopy management")),
            new TermSpec("onto-act-thin", "疏果定果", "action", List.of("疏果", "定果", "fruit thinning", "hand thinning")),
            new TermSpec("onto-act-water", "控水防裂", "action", List.of("控水", "防裂", "排水", "灌溉", "水肥一体化", "irrigation", "water management", "drip irrigation", "drainage", "fruit cracking", "deficit irrigation")),
            new TermSpec("onto-act-spray", "采后喷雾", "action", List.of("采后喷雾", "叶面喷施", "foliar spray", "foliar feeding", "ipm spray")),
            new TermSpec("onto-act-harvest-cool", "采收与预冷", "action", List.of("田间预冷", "采后转运", "预冷", "precooling", "cold chain", "cold storage")),

            // Formulas / Treatments / Standards (肥药与标准 - bilingual CN/EN)
            new TermSpec("onto-tx-purple-soil", "紫色土基肥配方", "source", List.of("紫色土果园", "紫色土园")),
            new TermSpec("onto-tx-yellow-soil", "黄泥土基肥配方", "source", List.of("黄泥土果园")),
            new TermSpec("onto-tx-organic", "有机无机复混肥", "source", List.of("有机无机复混肥", "有机长效复合肥", "organic fertilizer", "compost")),
            new TermSpec("onto-tx-micro", "硅钙镁锌硼水溶肥", "source", List.of("硅钙镁锌硼", "菌剂中微肥", "微肥", "calcium foliar", "boron", "micronutrient")),
            new TermSpec("onto-tx-lime-sulfur", "石硫合剂", "source", List.of("石硫合剂", "lime sulfur", "lime-sulfur", "calcium polysulfide")),
            new TermSpec("onto-tx-fungicide", "杀菌防病药剂", "source", List.of("杀菌剂", "波尔多液", "代森锰锌", "多菌灵", "铜制剂", "苯醚甲环唑", "戊唑醇", "fungicide", "bordeaux", "mancozeb", "copper", "difenoconazole", "tebuconazole", "captan", "azoxystrobin", "spinosad", "pheromone trap"))
    );

    private final DataSource dataSource;
    private final UserOverlayKnowledgeGraphService userOverlayKg;

    public static List<CanonicalTerm> canonicalTerms() {
        return ONTOLOGY_TERMS.stream()
                .map(t -> new CanonicalTerm(t.id(), t.label(), t.category(), t.aliases()))
                .toList();
    }

    @Autowired
    public AgronomyOntologyGraphService(
            @Autowired(required = false) DataSource dataSource,
            @Autowired(required = false) UserOverlayKnowledgeGraphService userOverlayKg) {
        this.dataSource = dataSource;
        this.userOverlayKg = userOverlayKg;
    }

    /** Backwards-compatible 1-arg constructor for existing unit tests. */
    public AgronomyOntologyGraphService(DataSource dataSource) {
        this(dataSource, null);
    }

    public Map<String, Object> buildOntologyGraph(String sourceId) {
        return buildOntologyGraph(sourceId, null);
    }

    /**
     * Builds the read-only SYSTEM ontology base graph and dynamically merges the
     * authenticated user's USER_OVERLAY entities, incremental edges, excerpts, and media links.
     */
    public Map<String, Object> buildOntologyGraph(String sourceId, Long actorId) {
        Map<String, Object> response = new LinkedHashMap<>();
        if (dataSource == null) {
            response.put("status", "UNAVAILABLE");
            response.put("nodes", List.of());
            response.put("edges", List.of());
            return response;
        }

        List<ChunkRow> chunks = loadActiveChunks(sourceId);
        Map<String, NodeAccum> nodeMap = new LinkedHashMap<>();
        Map<String, EdgeAccum> edgeMap = new LinkedHashMap<>();

        for (ChunkRow row : chunks) {
            String hay = (row.docTitle + " " + row.content);
            List<TermSpec> matched = new ArrayList<>();
            for (TermSpec spec : ONTOLOGY_TERMS) {
                if (matchesAny(hay, spec.aliases())) {
                    matched.add(spec);
                    NodeAccum acc = nodeMap.computeIfAbsent(spec.id(), k -> new NodeAccum(spec));
                    acc.chunkCount++;
                    acc.docTitles.add(row.docTitle);
                    int candidateScore = scoreExcerptCandidate(row.docTitle, row.content, spec.aliases());
                    if (acc.excerpt == null || candidateScore > acc.excerptScore) {
                        String cand = extractBestSnippet(row.content, spec.aliases());
                        if (cand != null && !cand.isBlank()) {
                            acc.excerpt = cand;
                            acc.excerptScore = candidateScore;
                        }
                    }
                }
            }

            // Build meaningful directed agronomy relationships within the same chunk
            for (TermSpec a : matched) {
                for (TermSpec b : matched) {
                    if (a.id().equals(b.id())) continue;
                    String rel = relationBetween(a.category(), b.category());
                    if (rel == null) continue;
                    String edgeKey = a.id() + "->" + b.id() + ":" + rel;
                    EdgeAccum ea = edgeMap.computeIfAbsent(edgeKey, k -> new EdgeAccum(a.id(), b.id(), rel));
                    ea.weight++;
                }
            }
        }

        // Query-time Overlay view for current user (read-only SYSTEM base is never mutated)
        UserOverlayKnowledgeGraphService.UserOverlayGraphData overlay =
                (actorId != null && actorId > 0 && userOverlayKg != null)
                        ? userOverlayKg.loadUserOverlayView(actorId)
                        : UserOverlayKnowledgeGraphService.UserOverlayGraphData.empty();

        // Convert immutable SYSTEM nodes + overlay supplemental view (non-destructive merge)
        List<Map<String, Object>> nodes = new ArrayList<>();
        Set<String> presentNodeIds = new LinkedHashSet<>();
        int overlayEnrichedSystemCount = 0;

        for (NodeAccum acc : nodeMap.values()) {
            String eid = acc.spec.id();
            var enr = overlay.systemEnrichments().get(eid);
            List<Map<String, Object>> media = overlay.mediaByEntity().getOrDefault(eid, List.of());
            boolean hasOverlay = (enr != null && enr.chunkCount > 0) || !media.isEmpty();
            if (hasOverlay) overlayEnrichedSystemCount++;

            LinkedHashSet<String> mergedOverlayTitles = new LinkedHashSet<>();
            LinkedHashSet<String> mergedOverlayDocIds = new LinkedHashSet<>();
            if (enr != null) mergedOverlayTitles.addAll(enr.docTitles);
            for (Map<String, Object> m : media) {
                Object dt = m.get("docTitle");
                if (dt != null && !String.valueOf(dt).isBlank()) mergedOverlayTitles.add(String.valueOf(dt).trim());
                Object did = m.get("docId");
                if (did != null && !String.valueOf(did).isBlank()) mergedOverlayDocIds.add(String.valueOf(did).trim());
            }
            int mergedOverlayDocCount = hasOverlay
                    ? Math.max(1, Math.max(mergedOverlayDocIds.size(), mergedOverlayTitles.size()))
                    : 0;
            List<String> overlayTitleList = new ArrayList<>(mergedOverlayTitles);

            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("category", acc.spec.category());
            meta.put("scope", hasOverlay ? "SYSTEM_WITH_OVERLAY" : "SYSTEM");
            meta.put("chunkCount", acc.chunkCount);
            meta.put("documentCount", acc.docTitles.size());
            meta.put("sourceDocuments", new ArrayList<>(acc.docTitles).subList(0, Math.min(4, acc.docTitles.size())));
            meta.put("excerpt", acc.excerpt == null ? "" : acc.excerpt);
            if (hasOverlay) {
                meta.put("overlayChunkCount", enr == null ? 0 : enr.chunkCount);
                meta.put("overlayDocumentCount", mergedOverlayDocCount);
                meta.put("overlaySourceDocuments", overlayTitleList.subList(0, Math.min(4, overlayTitleList.size())));
                if (enr != null && enr.excerpt != null && !enr.excerpt.isBlank()) {
                    meta.put("overlayExcerpt", enr.excerpt);
                }
            }
            if (!media.isEmpty()) {
                meta.put("overlayMedia", media);
            }

            Map<String, Object> n = new LinkedHashMap<>();
            n.put("id", eid);
            n.put("label", acc.spec.label());
            n.put("category", acc.spec.category());
            n.put("scope", hasOverlay ? "SYSTEM_WITH_OVERLAY" : "SYSTEM");
            String baseSummary = buildNodeSummary(acc);
            n.put("summary", hasOverlay
                    ? baseSummary + " + 您上传的 " + mergedOverlayDocCount + " 篇个人文档叠加"
                    : baseSummary);
            n.put("chunkCount", acc.chunkCount + (enr == null ? 0 : enr.chunkCount));
            n.put("metadata", meta);
            nodes.add(n);
            presentNodeIds.add(eid);
        }

        // Also include SYSTEM canonical terms that were NOT in admin chunks yet but ARE enriched by user overlay
        for (TermSpec spec : ONTOLOGY_TERMS) {
            if (presentNodeIds.contains(spec.id())) continue;
            var enr = overlay.systemEnrichments().get(spec.id());
            List<Map<String, Object>> media = overlay.mediaByEntity().getOrDefault(spec.id(), List.of());
            if ((enr == null || enr.chunkCount == 0) && media.isEmpty()) continue;
            overlayEnrichedSystemCount++;

            LinkedHashSet<String> mergedOverlayTitles = new LinkedHashSet<>();
            LinkedHashSet<String> mergedOverlayDocIds = new LinkedHashSet<>();
            if (enr != null) mergedOverlayTitles.addAll(enr.docTitles);
            for (Map<String, Object> m : media) {
                Object dt = m.get("docTitle");
                if (dt != null && !String.valueOf(dt).isBlank()) mergedOverlayTitles.add(String.valueOf(dt).trim());
                Object did = m.get("docId");
                if (did != null && !String.valueOf(did).isBlank()) mergedOverlayDocIds.add(String.valueOf(did).trim());
            }
            int mergedOverlayDocCount = Math.max(1, Math.max(mergedOverlayDocIds.size(), mergedOverlayTitles.size()));
            List<String> overlayTitleList = new ArrayList<>(mergedOverlayTitles);

            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("category", spec.category());
            meta.put("scope", "SYSTEM_WITH_OVERLAY");
            meta.put("chunkCount", 0);
            meta.put("overlayChunkCount", enr == null ? 0 : enr.chunkCount);
            meta.put("overlayDocumentCount", mergedOverlayDocCount);
            meta.put("sourceDocuments", List.of());
            meta.put("overlaySourceDocuments", overlayTitleList);
            meta.put("excerpt", "");
            if (enr != null && enr.excerpt != null && !enr.excerpt.isBlank()) {
                meta.put("overlayExcerpt", enr.excerpt);
            }
            if (!media.isEmpty()) meta.put("overlayMedia", media);
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("id", spec.id());
            n.put("label", spec.label());
            n.put("category", spec.category());
            n.put("scope", "SYSTEM_WITH_OVERLAY");
            n.put("summary", "系统农艺本体 · 叠加自您上传的 " + mergedOverlayDocCount + " 篇个人文档");
            n.put("chunkCount", enr == null ? 0 : enr.chunkCount);
            n.put("metadata", meta);
            nodes.add(n);
            presentNodeIds.add(spec.id());
        }

        // Append user's novel USER_OVERLAY entities
        int overlayEntityCount = 0;
        for (Map<String, Object> uNode : overlay.overlayEntities()) {
            String eid = String.valueOf(uNode.get("id"));
            if (presentNodeIds.contains(eid)) continue;
            Map<String, Object> copy = new LinkedHashMap<>(uNode);
            @SuppressWarnings("unchecked")
            Map<String, Object> meta = new LinkedHashMap<>((Map<String, Object>) copy.getOrDefault("metadata", Map.of()));
            List<Map<String, Object>> media = overlay.mediaByEntity().getOrDefault(eid, List.of());
            if (!media.isEmpty()) meta.put("overlayMedia", media);
            copy.put("metadata", meta);
            nodes.add(copy);
            presentNodeIds.add(eid);
            overlayEntityCount++;
        }

        // Keep top SYSTEM edges (max 4 outgoing per node, max 56 edges total)
        List<EdgeAccum> sortedEdges = new ArrayList<>(edgeMap.values());
        sortedEdges.sort(Comparator.comparingInt((EdgeAccum e) -> e.weight).reversed());
        Map<String, Integer> outDeg = new HashMap<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        Set<String> edgeKeys = new HashSet<>();
        for (EdgeAccum e : sortedEdges) {
            if (edges.size() >= 56) break;
            int d = outDeg.getOrDefault(e.source, 0);
            if (d >= 4) continue;
            outDeg.put(e.source, d + 1);
            Map<String, Object> em = new LinkedHashMap<>();
            em.put("id", "onto-edge-" + edges.size());
            em.put("source", e.source);
            em.put("target", e.target);
            em.put("label", e.label);
            em.put("weight", e.weight);
            em.put("scope", "SYSTEM");
            edges.add(em);
            edgeKeys.add(e.source + "->" + e.target + ":" + e.label);
        }

        // Append user's incremental USER_OVERLAY edges (never modifying SYSTEM edges)
        int overlayEdgeCount = 0;
        for (Map<String, Object> ue : overlay.overlayEdges()) {
            String src = String.valueOf(ue.get("source"));
            String tgt = String.valueOf(ue.get("target"));
            String lbl = String.valueOf(ue.get("label"));
            if (!presentNodeIds.contains(src) || !presentNodeIds.contains(tgt)) continue;
            if (!edgeKeys.add(src + "->" + tgt + ":" + lbl)) continue;
            edges.add(new LinkedHashMap<>(ue));
            overlayEdgeCount++;
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("scannedChunks", chunks.size());
        summary.put("entityCount", nodes.size());
        summary.put("relationCount", edges.size());
        summary.put("overlayEntityCount", overlayEntityCount);
        summary.put("overlayEnrichedSystemCount", overlayEnrichedSystemCount);
        summary.put("overlayEdgeCount", overlayEdgeCount);

        response.put("status", nodes.isEmpty() ? "EMPTY" : "READY");
        response.put("nodes", nodes);
        response.put("edges", edges);
        response.put("summary", summary);
        return response;
    }

    private List<ChunkRow> loadActiveChunks(String sourceId) {
        List<ChunkRow> rows = new ArrayList<>();
        boolean filterSource = sourceId != null && !sourceId.isBlank();
        String sql = "SELECT c.chunk_id, COALESCE(d.title, c.title, '') AS doc_title, c.content " +
                "FROM knowledge_chunks c " +
                "JOIN knowledge_documents d ON c.document_id = d.document_id " +
                "WHERE d.status = 'ACTIVE' AND (d.current_version_id IS NULL OR c.version_id = d.current_version_id) " +
                (filterSource ? "AND c.source_id = ? " : "") +
                "ORDER BY c.created_at DESC LIMIT 600";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            if (filterSource) ps.setString(1, sourceId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new ChunkRow(rs.getString(1), rs.getString(2), rs.getString(3)));
                }
            }
        } catch (Exception ex) {
            log.warn("Ontology chunk load failed: {}", ex.getMessage());
        }
        return rows;
    }

    private boolean matchesAny(String text, List<String> aliases) {
        if (text == null || aliases == null) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        for (String a : aliases) {
            if (a != null && !a.isBlank() && lower.contains(a.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    private String relationBetween(String catA, String catB) {
        if ("phenology".equals(catA) && "disease".equals(catB)) return "易发于";
        if ("phenology".equals(catA) && "action".equals(catB)) return "核心农事";
        if ("action".equals(catA) && "source".equals(catB)) return "推荐处方";
        if ("disease".equals(catA) && "source".equals(catB)) return "推荐防治";
        if ("disease".equals(catA) && "action".equals(catB)) return "防控措施";
        return null;
    }

    private int scoreExcerptCandidate(String docTitle, String content, List<String> aliases) {
        int score = 0;
        String title = docTitle == null ? "" : docTitle;
        String text = content == null ? "" : content;
        for (String a : aliases) {
            if (a == null || a.isBlank()) continue;
            if (title.contains(a)) score += 60;
            int idx = text.indexOf(a);
            if (idx >= 0) {
                score += idx < 80 ? 35 : 15;
                int count = 0;
                int pos = idx;
                while (pos >= 0 && count < 4) {
                    count++;
                    pos = text.indexOf(a, pos + a.length());
                }
                score += count * 8;
            }
        }
        return score;
    }

    private String extractBestSnippet(String content, List<String> aliases) {
        if (content == null || content.isBlank()) return "";
        String clean = content.replaceAll("\\s+", " ").trim();
        String[] sentences = clean.split("(?<=[。！？；;])");
        for (String a : aliases) {
            if (a == null || a.isBlank()) continue;
            for (int i = 0; i < sentences.length; i++) {
                String s = sentences[i].trim();
                if (s.contains(a)) {
                    StringBuilder sb = new StringBuilder(s);
                    if (sb.length() < 55 && i + 1 < sentences.length) {
                        sb.append(sentences[i + 1].trim());
                    }
                    String out = cleanLeadingFragment(sb.toString().trim());
                    return out.length() > 115 ? out.substring(0, 115) + "…" : out;
                }
            }
        }
        return clean.length() > 110 ? clean.substring(0, 110) + "…" : clean;
    }

    private String cleanLeadingFragment(String text) {
        if (text == null) return "";
        String cleaned = text.replaceAll("^[，,、。；;：:）)】\s]+", "")
                .replaceAll("[∽∞―～]", "~")
                .replace("％", "%")
                .trim();
        if (cleaned.matches("^(?:的|了|和|与|及|或).*") && cleaned.length() > 24) {
            int p = cleaned.indexOf('，');
            if (p > 0 && p < 18) cleaned = cleaned.substring(p + 1).trim();
        }
        return cleaned;
    }

    private String buildNodeSummary(NodeAccum acc) {
        String catCn = switch (acc.spec.category()) {
            case "phenology" -> "脆李关键物候期";
            case "disease" -> "脆李高发病虫害";
            case "action" -> "标准化农事措施";
            default -> "农事肥药与标准配方";
        };
        return catCn + " · 源自 " + acc.docTitles.size() + " 篇规范文档（" + acc.chunkCount + " 条知识切片）";
    }

    private record ChunkRow(String chunkId, String docTitle, String content) {}

    private static class NodeAccum {
        final TermSpec spec;
        int chunkCount = 0;
        final LinkedHashSet<String> docTitles = new LinkedHashSet<>();
        String excerpt;
        int excerptScore = -1;
        NodeAccum(TermSpec spec) { this.spec = spec; }
    }

    private static class EdgeAccum {
        final String source, target, label;
        int weight = 0;
        EdgeAccum(String s, String t, String l) { source = s; target = t; label = l; }
    }
}
