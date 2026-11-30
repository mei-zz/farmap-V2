package com.mei.zhgy.service.knowledge;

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
 * directly from persisted `knowledge_chunks` (511+ real chunks) in MySQL.
 */
@Service
public class AgronomyOntologyGraphService {
    private static final Logger log = LoggerFactory.getLogger(AgronomyOntologyGraphService.class);

    private record TermSpec(String id, String label, String category, List<String> aliases) {}

    private static final List<TermSpec> ONTOLOGY_TERMS = List.of(
            // Phenology (物候期)
            new TermSpec("onto-pheno-dormancy", "休眠期", "phenology", List.of("休眠期")),
            new TermSpec("onto-pheno-bud", "萌动期", "phenology", List.of("萌动期", "萌芽期")),
            new TermSpec("onto-pheno-white", "露白期", "phenology", List.of("露白期")),
            new TermSpec("onto-pheno-early-bloom", "初花期", "phenology", List.of("初花期")),
            new TermSpec("onto-pheno-full-bloom", "盛花期", "phenology", List.of("盛花期")),
            new TermSpec("onto-pheno-petal-fall", "谢花期", "phenology", List.of("谢花期", "落花")),
            new TermSpec("onto-pheno-young-fruit", "幼果期", "phenology", List.of("幼果期", "坐果")),
            new TermSpec("onto-pheno-pit", "硬核期", "phenology", List.of("硬核期")),
            new TermSpec("onto-pheno-swelling", "果实膨大期", "phenology", List.of("果实膨大期", "膨果期")),
            new TermSpec("onto-pheno-harvest", "采收期", "phenology", List.of("采收期")),
            new TermSpec("onto-pheno-post-harvest", "采后期", "phenology", List.of("采后期", "采后管理", "采后恢复")),
            new TermSpec("onto-pheno-leaf-fall", "落叶期", "phenology", List.of("落叶期")),

            // Diseases & Pests (病虫害)
            new TermSpec("onto-dis-bacterial-spot", "细菌性穿孔病", "disease", List.of("细菌性穿孔病", "穿孔病")),
            new TermSpec("onto-dis-pocket", "李袋果病", "disease", List.of("李袋果病", "袋果病")),
            new TermSpec("onto-dis-red-spot", "李红点病", "disease", List.of("李红点病", "红点病")),
            new TermSpec("onto-dis-rust", "桃褐锈病", "disease", List.of("桃褐锈病", "褐锈病", "锈病")),
            new TermSpec("onto-dis-brown-rot", "褐腐病", "disease", List.of("褐腐病")),
            new TermSpec("onto-dis-gummosis", "流胶病", "disease", List.of("流胶病")),
            new TermSpec("onto-dis-anthracnose", "炭疽病", "disease", List.of("炭疽病")),
            new TermSpec("onto-pest-sawfly", "李实蜂", "disease", List.of("李实蜂", "李食蜂")),
            new TermSpec("onto-pest-borer", "食心虫", "disease", List.of("食心虫")),
            new TermSpec("onto-pest-aphid", "蚜虫", "disease", List.of("蚜虫")),
            new TermSpec("onto-pest-mite", "红蜘蛛", "disease", List.of("红蜘蛛", "叶螨")),
            new TermSpec("onto-pest-scale", "桑白蚧", "disease", List.of("桑白蚧", "介壳虫")),

            // Farming Actions (农事措施)
            new TermSpec("onto-act-clean", "冬季清园", "action", List.of("清园", "刮除老翘皮")),
            new TermSpec("onto-act-base-fert", "采后施基肥", "action", List.of("施基肥", "秋施基肥", "基肥")),
            new TermSpec("onto-act-deep-plow", "深翻改土", "action", List.of("深翻土壤", "深翻改土", "深翻")),
            new TermSpec("onto-act-prune", "合理修剪", "action", List.of("合理修剪", "冬季修剪", "疏枝", "拉枝")),
            new TermSpec("onto-act-thin", "疏果定果", "action", List.of("疏果", "定果")),
            new TermSpec("onto-act-water", "控水防裂", "action", List.of("控水", "防裂", "排水")),
            new TermSpec("onto-act-spray", "采后喷雾", "action", List.of("采后喷雾", "叶面喷施")),
            new TermSpec("onto-act-harvest-cool", "采收与预冷", "action", List.of("田间预冷", "采后转运", "预冷")),

            // Formulas / Treatments / Standards (肥药与标准)
            new TermSpec("onto-tx-purple-soil", "紫色土基肥配方", "source", List.of("紫色土果园", "紫色土园")),
            new TermSpec("onto-tx-yellow-soil", "黄泥土基肥配方", "source", List.of("黄泥土果园")),
            new TermSpec("onto-tx-organic", "有机无机复混肥", "source", List.of("有机无机复混肥", "有机长效复合肥")),
            new TermSpec("onto-tx-micro", "硅钙镁锌硼水溶肥", "source", List.of("硅钙镁锌硼", "菌剂中微肥", "微肥")),
            new TermSpec("onto-tx-lime-sulfur", "石硫合剂", "source", List.of("石硫合剂")),
            new TermSpec("onto-tx-fungicide", "杀菌防病药剂", "source", List.of("杀菌剂", "波尔多液", "代森锰锌", "多菌灵", "铜制剂"))
    );

    private final DataSource dataSource;

    public AgronomyOntologyGraphService(@Autowired(required = false) DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public Map<String, Object> buildOntologyGraph(String sourceId) {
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

        // Convert to clean nodes & top strongest edges (prevent visual spaghetti while keeping rich connectivity)
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (NodeAccum acc : nodeMap.values()) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("category", acc.spec.category());
            meta.put("chunkCount", acc.chunkCount);
            meta.put("documentCount", acc.docTitles.size());
            meta.put("sourceDocuments", new ArrayList<>(acc.docTitles).subList(0, Math.min(4, acc.docTitles.size())));
            meta.put("excerpt", acc.excerpt == null ? "" : acc.excerpt);

            Map<String, Object> n = new LinkedHashMap<>();
            n.put("id", acc.spec.id());
            n.put("label", acc.spec.label());
            n.put("category", acc.spec.category());
            n.put("summary", buildNodeSummary(acc));
            n.put("chunkCount", acc.chunkCount);
            n.put("metadata", meta);
            nodes.add(n);
        }

        // Keep top edges per source node (max 4 outgoing per node, max 56 edges total) for clean layout
        List<EdgeAccum> sortedEdges = new ArrayList<>(edgeMap.values());
        sortedEdges.sort(Comparator.comparingInt((EdgeAccum e) -> e.weight).reversed());
        Map<String, Integer> outDeg = new HashMap<>();
        List<Map<String, Object>> edges = new ArrayList<>();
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
            edges.add(em);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("scannedChunks", chunks.size());
        summary.put("entityCount", nodes.size());
        summary.put("relationCount", edges.size());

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
        for (String a : aliases) {
            if (text.contains(a)) return true;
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
