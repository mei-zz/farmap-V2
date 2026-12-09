package com.mei.zhgy.service.docupload;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight Cross-Lingual Agronomy Query Expander (P1 #4):
 * Expands Chinese agricultural, water-stewardship, soil-erosion, IPM, fungicide, PHI/REI, and
 * young-tree dosage queries into canonical English terms (and vice versa) so BM25 & SQL lexical
 * pre-fetch accurately hit deep pages inside long English agricultural PDFs (e.g., 81-page water
 * guidebooks, OSU stone-fruit pest guides, NIAB plum IPM manuals) without extra LLM latency.
 */
public final class CrossLingualAgronomyQueryExpander {
    private static final Pattern PAGE_HINT_PATTERN = Pattern.compile("(?:第\\s*(\\d{1,3})\\s*页|\\b(?:page|p\\.?)\\s*(\\d{1,3})\\b)", Pattern.CASE_INSENSITIVE);

    private record Mapping(List<String> triggers, List<String> expansions) {}

    private static final List<Mapping> BILINGUAL_MAP = List.of(
            // Water stewardship & climate resilience (Slow / Spread / Sink / Clean & erosion)
            new Mapping(List.of("水资源", "节水", "保水", "水源", "流域", "水分管理"),
                    List.of("water", "watershed", "catchment", "conservation", "water management")),
            new Mapping(List.of("慢流", "减速", "缓流", "径流"),
                    List.of("slow", "runoff", "velocity")),
            new Mapping(List.of("扩散", "分散", "漫流"),
                    List.of("spread", "sheet flow")),
            new Mapping(List.of("下渗", "入渗", "渗蓄", "蓄水", "渗透"),
                    List.of("sink", "infiltration", "percolation", "recharge")),
            new Mapping(List.of("净化", "过滤", "清洁", "滤除"),
                    List.of("clean", "filtration", "filter", "riparian")),
            new Mapping(List.of("四原则", "原则", "4原则"),
                    List.of("slow", "spread", "sink", "clean", "principles")),
            new Mapping(List.of("土壤侵蚀", "水土流失", "侵蚀", "冲刷", "沟蚀", "面蚀", "风蚀"),
                    List.of("erosion", "soil erosion", "sheet", "rill", "gully", "wind erosion", "sediment")),
            new Mapping(List.of("坡地", "梯田", "等高", "排水沟", "蓄水池", "截水沟"),
                    List.of("slope", "contour", "swale", "terrace", "drainage", "berm", "pond")),
            new Mapping(List.of("有机质", "覆盖", "生草", "堆肥", "土壤健康"),
                    List.of("organic matter", "mulch", "cover crop", "compost", "soil health")),
            new Mapping(List.of("灌溉", "滴灌", "控水", "裂果"),
                    List.of("irrigation", "drip", "deficit", "cracking", "moisture")),
            new Mapping(List.of("气候", "干旱", "暴雨", "洪涝", "极端天气"),
                    List.of("climate", "drought", "rainfall", "storm", "flood", "resilience")),

            // Stone fruit / Plum diseases & pests (OSU / NIAB)
            new Mapping(List.of("褐腐病", "花腐"),
                    List.of("brown rot", "monilinia", "blossom blight")),
            new Mapping(List.of("细菌性穿孔病", "穿孔病", "溃疡"),
                    List.of("bacterial canker", "bacterial spot", "shot hole", "pseudomonas", "xanthomonas")),
            new Mapping(List.of("流胶病", "流胶"),
                    List.of("gummosis", "canker")),
            new Mapping(List.of("食心虫", "李小食心虫", "蛀果"),
                    List.of("plum fruit moth", "grapholita", "oriental fruit moth", "borer", "codling")),
            new Mapping(List.of("蚜虫"),
                    List.of("aphid", "mealy plum aphid", "leaf-curling")),
            new Mapping(List.of("红蜘蛛", "叶螨", "害螨"),
                    List.of("spider mite", "mite", "panonychus", "tetranychus")),
            new Mapping(List.of("李实蜂", "食蜂"),
                    List.of("plum sawfly", "hoplocampa")),
            new Mapping(List.of("桑白蚧", "介壳虫"),
                    List.of("scale", "san jose scale")),

            // Fungicides, PHI/REI, dosage & young-tree conversion
            new Mapping(List.of("安全间隔期", "采前间隔", "间隔期", "phi"),
                    List.of("phi", "pre-harvest", "preharvest", "days to harvest")),
            new Mapping(List.of("再进入间隔", "重入间隔", "rei"),
                    List.of("rei", "restricted-entry", "re-entry")),
            new Mapping(List.of("药剂", "杀菌剂", "杀虫剂", "农药", "防治", "施药", "打药"),
                    List.of("fungicide", "insecticide", "pesticide", "spray", "active ingredient", "control", "ipm")),
            new Mapping(List.of("用量", "剂量", "折算", "稀释", "每亩", "每公顷", "配比", "兑水"),
                    List.of("rate", "dosage", "acre", "hectare", "dilution", "application", "per acre", "trv")),
            new Mapping(List.of("幼树", "3年生", "三年生", "未结果", "小树", "树冠"),
                    List.of("young", "non-bearing", "tree row volume", "canopy", "small tree", "age", "bearing")),
            new Mapping(List.of("石硫合剂"),
                    List.of("lime sulfur", "calcium polysulfide")),
            new Mapping(List.of("铜制剂", "波尔多液"),
                    List.of("copper", "bordeaux", "fixed copper")),
            new Mapping(List.of("苯醚甲环唑"),
                    List.of("difenoconazole", "inspire")),
            new Mapping(List.of("戊唑醇"),
                    List.of("tebuconazole")),
            new Mapping(List.of("克菌丹"),
                    List.of("captan")),
            new Mapping(List.of("嘧菌酯"),
                    List.of("azoxystrobin", "abound")),
            new Mapping(List.of("休眠期", "清园"),
                    List.of("dormant", "delayed dormant", "sanitation")),
            new Mapping(List.of("花期", "盛花", "谢花"),
                    List.of("bloom", "blossom", "petal fall", "shuck split")),
            new Mapping(List.of("采收", "采摘", "采前"),
                    List.of("harvest", "pre-harvest", "picking")),
            new Mapping(List.of("修剪"),
                    List.of("pruning", "canopy")),

            // Reverse EN -> CN hints for English queries over Chinese docs
            new Mapping(List.of("brown rot", "monilinia"), List.of("褐腐病")),
            new Mapping(List.of("plum fruit moth", "grapholita"), List.of("食心虫", "李小食心虫")),
            new Mapping(List.of("bacterial canker", "shot hole"), List.of("细菌性穿孔病", "穿孔病")),
            new Mapping(List.of("erosion", "soil erosion"), List.of("土壤侵蚀", "水土流失")),
            new Mapping(List.of("lime sulfur"), List.of("石硫合剂"))
    );

    private CrossLingualAgronomyQueryExpander() {}

    public static ExpandedQuery expand(String query) {
        if (query == null || query.isBlank()) {
            return new ExpandedQuery("", List.of(), null);
        }
        String lower = query.toLowerCase(Locale.ROOT);
        List<Mapping> matchedMappings = new ArrayList<>();
        for (Mapping m : BILINGUAL_MAP) {
            for (String trig : m.triggers()) {
                if (lower.contains(trig.toLowerCase(Locale.ROOT))) {
                    matchedMappings.add(m);
                    break;
                }
            }
        }
        // Round-robin across ALL triggered concepts so multi-concept queries (e.g. water + 4 principles + soil erosion)
        // guarantee primary English anchors for every concept instead of starving later topics.
        LinkedHashSet<String> extra = new LinkedHashSet<>();
        int maxTerms = 24;
        for (int pass = 0; pass < 4 && extra.size() < maxTerms; pass++) {
            for (Mapping m : matchedMappings) {
                if (pass < m.expansions().size()) {
                    String exp = m.expansions().get(pass);
                    if (!lower.contains(exp.toLowerCase(Locale.ROOT))) {
                        extra.add(exp);
                    }
                    if (extra.size() >= maxTerms) break;
                }
            }
        }

        Integer pageHint = null;
        Matcher pm = PAGE_HINT_PATTERN.matcher(query);
        if (pm.find()) {
            String num = pm.group(1) != null ? pm.group(1) : pm.group(2);
            try {
                int p = Integer.parseInt(num);
                if (p > 0 && p <= 999) pageHint = p;
            } catch (NumberFormatException ignored) { /* ignore */ }
        }

        String expandedText = extra.isEmpty() ? query : (query + " " + String.join(" ", extra));
        return new ExpandedQuery(expandedText, new ArrayList<>(extra), pageHint);
    }

    public record ExpandedQuery(String expandedText, List<String> addedTerms, Integer pageHint) {}
}
