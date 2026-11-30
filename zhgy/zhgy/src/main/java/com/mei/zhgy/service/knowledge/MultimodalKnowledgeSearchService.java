package com.mei.zhgy.service.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.QueryResults;
import io.milvus.grpc.SearchResults;
import io.milvus.param.MetricType;
import io.milvus.param.R;
import io.milvus.param.collection.LoadCollectionParam;
import io.milvus.param.dml.QueryParam;
import io.milvus.param.dml.SearchParam;
import io.milvus.response.QueryResultsWrapper;
import io.milvus.response.SearchResultsWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unified Multimodal Knowledge RAG Engine:
 * - Parallel Text + Vision Retrieval (CompletableFuture) + 10-min TTL LRU Vision Embedding Cache
 * - P0 Crop / Knowledge Source Hard Isolation (prevents cross-crop leakage e.g. citrus in plum search)
 * - P1 Deterministic Agronomy Conflict Detection (tank-mix incompatibility, bloom spray hazard, PHI, dosage spread)
 * - P1 Token Budget + Per-Document Diversity Cap + Near-Duplicate Suppression (4-gram Jaccard)
 */
@Service
public class MultimodalKnowledgeSearchService {
    private static final Logger log = LoggerFactory.getLogger(MultimodalKnowledgeSearchService.class);
    public static final String REF_COLLECTION = "farmap_reference_images_v1";
    public static final String VISION_MODEL = "tongyi-embedding-vision-plus-2026-03-06";
    public static final int VISION_DIM = 1152;
    private static final double HIGH_CONFIDENCE = 0.68;
    private static final double MEDIUM_CONFIDENCE = 0.48;
    private static final long VISION_CACHE_TTL_MS = 10 * 60 * 1000L;
    private static final int VISION_CACHE_MAX = 128;
    private static final List<String> REF_FIELDS = List.of(
            "ref_id", "crop", "ref_type", "stage_code", "disease_key",
            "label_cn", "source_subdir", "file_name", "image_url", "embedding_model"
    );
    private static final List<String> NON_PLUM_CROP_TOKENS = List.of(
            "春见", "橘橙", "柑橘", "耙耙柑", "脐橙", "砂糖橘", "沃柑", "血橙", "柚子", "柠檬",
            "苹果", "葡萄", "猕猴桃", "水稻", "玉米", "小麦", "马铃薯", "辣椒", "番茄"
    );
    private static final Pattern KG_PER_TREE_PATTERN = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(?:kg|公斤|千克)\\s*[/／每]?\\s*株", Pattern.CASE_INSENSITIVE);

    private final MilvusServiceClient milvus;
    private final QwenKnowledgeVectorStore qwenVectors;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .build();
    private final ExecutorService ragPool = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "farmap-mm-rag");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, CachedEmbedding> visionTextCache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedEmbedding> eldest) {
                    return size() > VISION_CACHE_MAX;
                }
            });
    private volatile boolean refCollectionLoaded = false;

    @Value("${bailian.api.key:${BAILIAN_API_KEY:${APIKEY:}}}")
    private String bailianApiKey;

    @Value("${bailian.api.url:https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions}")
    private String bailianBaseUrl;

    public MultimodalKnowledgeSearchService(
            @Autowired(required = false) MilvusServiceClient milvus,
            @Autowired(required = false) QwenKnowledgeVectorStore qwenVectors) {
        this.milvus = milvus;
        this.qwenVectors = qwenVectors;
    }

    /** Backwards-compatible 7-arg overload. */
    public Map<String, Object> search(Long actorId, String query, String imageDataUrl,
                                      String refType, int topKImages, int topKChunks, boolean includeChunks) {
        return search(actorId, query, imageDataUrl, refType, topKImages, topKChunks, includeChunks,
                null, null, 2000, 2);
    }

    public Map<String, Object> search(Long actorId, String query, String imageDataUrl,
                                      String refType, int topKImages, int topKChunks, boolean includeChunks,
                                      String sourceId, String crop, int maxContextTokens, int maxChunksPerDocument) {
        long t0 = System.currentTimeMillis();
        String cleanQuery = query == null ? "" : query.trim();
        boolean hasImage = imageDataUrl != null && !imageDataUrl.isBlank();
        boolean hasText = !cleanQuery.isEmpty();

        String resolvedMode = hasImage && hasText ? "HYBRID"
                : hasImage ? (includeChunks ? "IMAGE_TO_TEXT" : "IMAGE_TO_IMAGE")
                : "TEXT_TO_IMAGE";

        int imgLimit = Math.max(1, Math.min(12, topKImages <= 0 ? 6 : topKImages));
        int chunkLimit = Math.max(1, Math.min(12, topKChunks <= 0 ? 6 : topKChunks));
        int tokenBudget = Math.max(400, Math.min(6000, maxContextTokens <= 0 ? 2000 : maxContextTokens));
        int docCap = Math.max(1, Math.min(6, maxChunksPerDocument <= 0 ? 2 : maxChunksPerDocument));
        String cleanSourceId = sourceId == null ? "" : sourceId.trim();
        String effectiveCrop = normalizeCrop(crop, cleanSourceId, cleanQuery);

        String pipeline = hasImage ? "SCHEME_A_ANCHOR_CASCADE" : "DUAL_PARALLEL_HYBRID";
        int overFetchLimit = Math.min(20, Math.max(chunkLimit * 3, 12));

        // In TEXT_TO_IMAGE mode, execute Vision Retrieval and Text Hybrid Retrieval IN PARALLEL!
        CompletableFuture<QwenKnowledgeVectorStore.SearchResult> parallelTextFuture = null;
        if (!hasImage && includeChunks && hasText && qwenVectors != null && qwenVectors.isProductionEnabled()) {
            parallelTextFuture = CompletableFuture.supplyAsync(
                    () -> qwenVectors.searchResult(cleanQuery, actorId, overFetchLimit, true), ragPool);
        }

        // 1. Visual Space Search (1152-dim COSINE on farmap_reference_images_v1 + TTL LRU Cache)
        VisualSearchOutcome visual = runVisualSearch(hasText ? cleanQuery : null, hasImage ? imageDataUrl : null, refType, imgLimit);
        List<Map<String, Object>> referenceImages = visual.images;
        boolean degraded = visual.degraded;
        String degradedReason = visual.degradedReason;

        // 2. Confidence Gating for Image-driven Queries
        Double topScore = referenceImages.isEmpty() ? null : toDouble(referenceImages.get(0).get("score"));
        String primaryLabelCn = referenceImages.isEmpty() ? null : str(referenceImages.get(0).get("labelCn"));
        String primaryDiseaseKey = referenceImages.isEmpty() ? null : str(referenceImages.get(0).get("diseaseKey"));
        String primaryStageCode = referenceImages.isEmpty() ? null : str(referenceImages.get(0).get("stageCode"));

        String confidenceLevel = "NONE";
        String status = "OK";
        String userMessage = null;

        if (hasImage) {
            if (topScore == null) {
                confidenceLevel = "LOW_REJECTED";
                status = degraded ? "DEGRADED_UNAVAILABLE" : "REJECTED_OUT_OF_DOMAIN";
                userMessage = degraded
                        ? "多模态视觉向量服务暂时不可用，请改用文字关键词检索。"
                        : "未能从图鉴库中匹配到相似的脆李特征，请上传清晰的叶片、果实或树冠近景照片。";
            } else if (topScore >= HIGH_CONFIDENCE) {
                confidenceLevel = "HIGH";
                userMessage = "视觉特征高度相似（仅供参考，非最终确诊），已自动关联对应农事规范与图谱。";
            } else if (topScore >= MEDIUM_CONFIDENCE) {
                confidenceLevel = "MEDIUM";
                userMessage = "视觉特征中度相似，建议对比下方标准图鉴并结合田间实况或交由 AI 助手进一步诊断。";
            } else {
                confidenceLevel = "LOW_REJECTED";
                status = "REJECTED_OUT_OF_DOMAIN";
                userMessage = "上传图片与库内脆李病害/物候标准图相似度偏低，已暂停自动推荐防治方案，避免误导农事操作。";
            }
        } else if (degraded) {
            status = "DEGRADED_TEXT_ONLY";
        }

        // 3. Knowledge Text Retrieval (Parallel join or Scheme A Visual-Anchor Cascade)
        String effectiveTextQuery = cleanQuery;
        if (hasImage && !"LOW_REJECTED".equals(confidenceLevel) && primaryLabelCn != null && !primaryLabelCn.isBlank()) {
            effectiveTextQuery = hasText
                    ? (cleanQuery.contains(primaryLabelCn) ? cleanQuery : primaryLabelCn + " " + cleanQuery)
                    : primaryLabelCn;
        }

        QwenKnowledgeVectorStore.SearchResult rawTextRes = null;
        if (parallelTextFuture != null) {
            try {
                rawTextRes = parallelTextFuture.get(12, TimeUnit.SECONDS);
            } catch (Exception ex) {
                log.warn("Parallel text retrieval failed: {}", ex.getMessage());
            }
        } else if (includeChunks && qwenVectors != null && qwenVectors.isProductionEnabled()
                && effectiveTextQuery != null && !effectiveTextQuery.isBlank()
                && (!hasImage || !"LOW_REJECTED".equals(confidenceLevel))) {
            rawTextRes = qwenVectors.searchResult(effectiveTextQuery, actorId, overFetchLimit, true);
        }

        // 4. P0 Crop/Source Hard Isolation + P1 Per-Doc Cap + Near-Duplicate Suppression + Token Budget
        List<Map<String, Object>> knowledgeChunks = new ArrayList<>();
        int usedTokens = 0;
        int droppedByCrop = 0;
        int droppedByDocCap = 0;
        int droppedByDuplicate = 0;
        int droppedByBudget = 0;

        if (rawTextRes != null && rawTextRes.getHits() != null) {
            Map<String, Integer> docCounts = new HashMap<>();
            List<Set<String>> keptShingles = new ArrayList<>();

            // Two-pass filter: pass 1 enforces strict sourceId if provided; if 0 survive, pass 2 falls back to crop-only isolation
            List<QwenKnowledgeVectorStore.KnowledgeVectorHit> candidates = rawTextRes.getHits();
            boolean enforceSourceId = !cleanSourceId.isEmpty()
                    && candidates.stream().anyMatch(h -> cleanSourceId.equals(h.sourceId));

            for (QwenKnowledgeVectorStore.KnowledgeVectorHit hit : candidates) {
                if (knowledgeChunks.size() >= chunkLimit) break;

                if (enforceSourceId && !cleanSourceId.equals(hit.sourceId)) {
                    droppedByCrop++;
                    continue;
                }
                if (isCrossCropLeak(hit, effectiveCrop)) {
                    droppedByCrop++;
                    continue;
                }

                String docKey = hit.documentId != null && !hit.documentId.isBlank()
                        ? hit.documentId
                        : String.valueOf(hit.documentTitle);
                int curDocCount = docCounts.getOrDefault(docKey, 0);
                if (curDocCount >= docCap) {
                    droppedByDocCap++;
                    continue;
                }

                Set<String> shingles = build4Grams(hit.content);
                if (isNearDuplicate(shingles, keptShingles)) {
                    droppedByDuplicate++;
                    continue;
                }

                int chunkTokens = estimateTokens(hit.content);
                if (!knowledgeChunks.isEmpty() && usedTokens + chunkTokens > tokenBudget) {
                    droppedByBudget++;
                    continue;
                }

                docCounts.put(docKey, curDocCount + 1);
                keptShingles.add(shingles);
                usedTokens += chunkTokens;

                Map<String, Object> item = new LinkedHashMap<>();
                item.put("chunkId", hit.chunkId);
                item.put("sourceId", hit.sourceId);
                item.put("sourceName", hit.sourceName);
                item.put("documentId", hit.documentId);
                item.put("documentTitle", hit.documentTitle);
                item.put("relativePath", hit.relativePath);
                item.put("versionId", hit.versionId);
                item.put("score", Double.isFinite(hit.rerankScore) ? hit.rerankScore : hit.hybridScore);
                item.put("content", hit.content);
                item.put("snippet", buildMatchedSnippet(hit.content, effectiveTextQuery));
                item.put("estimatedTokens", chunkTokens);
                item.put("classification", hit.classification);
                item.put("matchedBy", hasImage ? "ANCHOR_CASCADE" : rawTextRes.getRetrievalProvider());
                knowledgeChunks.add(item);
            }
        }

        // 5. P1 Deterministic Agronomy Conflict Detection (zero extra LLM latency)
        List<Map<String, Object>> conflicts = detectAgronomyConflicts(knowledgeChunks, effectiveTextQuery, primaryLabelCn);

        Map<String, Object> recognition = new LinkedHashMap<>();
        recognition.put("confidenceLevel", confidenceLevel);
        recognition.put("topScore", topScore);
        recognition.put("primaryLabelCn", primaryLabelCn);
        recognition.put("diseaseKey", primaryDiseaseKey);
        recognition.put("stageCode", primaryStageCode);
        recognition.put("rewrittenQuery", effectiveTextQuery);

        Map<String, Object> budgetStats = new LinkedHashMap<>();
        budgetStats.put("maxTokens", tokenBudget);
        budgetStats.put("usedTokens", usedTokens);
        budgetStats.put("maxChunksPerDocument", docCap);
        budgetStats.put("keptChunks", knowledgeChunks.size());
        budgetStats.put("droppedByCrop", droppedByCrop);
        budgetStats.put("droppedByDocCap", droppedByDocCap);
        budgetStats.put("droppedByDuplicate", droppedByDuplicate);
        budgetStats.put("droppedByBudget", droppedByBudget);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("resolvedMode", resolvedMode);
        meta.put("pipeline", pipeline);
        meta.put("parallelized", parallelTextFuture != null);
        meta.put("visionCacheHit", visual.cacheHit);
        meta.put("isolatedCrop", effectiveCrop);
        meta.put("isolatedSourceId", cleanSourceId.isEmpty() ? null : cleanSourceId);
        meta.put("tokenBudget", budgetStats);
        meta.put("degraded", degraded);
        meta.put("degradedReason", degradedReason);
        meta.put("visionModel", VISION_MODEL);
        meta.put("latencyMs", System.currentTimeMillis() - t0);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", status);
        out.put("userMessage", userMessage);
        out.put("meta", meta);
        out.put("recognition", recognition);
        out.put("conflicts", conflicts);
        out.put("referenceImages", referenceImages);
        out.put("knowledgeChunks", knowledgeChunks);
        return out;
    }

    /** Fast metadata/keyword lookup for Entity Inspector reference atlas (no external API latency). */
    public List<Map<String, Object>> listReferenceImages(String keyword, String refType, int limit) {
        ensureRefCollectionLoaded();
        return fallbackReferenceByKeyword(keyword, refType, Math.max(1, Math.min(24, limit <= 0 ? 6 : limit)));
    }

    private VisualSearchOutcome runVisualSearch(String text, String imageDataUrl, String refType, int imgLimit) {
        boolean hasText = text != null && !text.isBlank();
        boolean hasImage = imageDataUrl != null && !imageDataUrl.isBlank();
        if (milvus == null) {
            return new VisualSearchOutcome(List.of(), true, "MILVUS_UNAVAILABLE", false);
        }
        ensureRefCollectionLoaded();
        try {
            boolean cacheHit = false;
            List<Float> vector = null;
            if (hasText && !hasImage) {
                String cacheKey = text.toLowerCase();
                CachedEmbedding cached = visionTextCache.get(cacheKey);
                if (cached != null && (System.currentTimeMillis() - cached.createdAtMs) < VISION_CACHE_TTL_MS) {
                    vector = cached.vector;
                    cacheHit = true;
                }
            }
            if (vector == null) {
                vector = embedMultimodal(hasText ? text : null, hasImage ? imageDataUrl : null);
                if (vector != null && vector.size() == VISION_DIM && hasText && !hasImage) {
                    visionTextCache.put(text.toLowerCase(), new CachedEmbedding(vector, System.currentTimeMillis()));
                }
            }
            if (vector != null && vector.size() == VISION_DIM) {
                List<Map<String, Object>> vecHits = searchReferenceVectors(vector, refType, imgLimit);
                if (hasText && !hasImage) {
                    List<Map<String, Object>> exactHits = fallbackReferenceByKeyword(text, refType, imgLimit);
                    LinkedHashMap<String, Map<String, Object>> merged = new LinkedHashMap<>();
                    for (Map<String, Object> item : exactHits) merged.put(str(item.get("refId")), item);
                    for (Map<String, Object> item : vecHits) merged.putIfAbsent(str(item.get("refId")), item);
                    List<Map<String, Object>> list = new ArrayList<>(merged.values());
                    if (list.size() > imgLimit) list = list.subList(0, imgLimit);
                    return new VisualSearchOutcome(list, false, null, cacheHit);
                }
                return new VisualSearchOutcome(vecHits, false, null, cacheHit);
            }
            List<Map<String, Object>> fb = hasText ? fallbackReferenceByKeyword(text, refType, imgLimit) : List.of();
            return new VisualSearchOutcome(fb, true, "VISION_EMBEDDING_UNAVAILABLE", false);
        } catch (Exception ex) {
            log.warn("Multimodal visual search degraded: {}", ex.getMessage());
            List<Map<String, Object>> fb = hasText ? fallbackReferenceByKeyword(text, refType, imgLimit) : List.of();
            return new VisualSearchOutcome(fb, true, ex.getClass().getSimpleName(), false);
        }
    }

    private String normalizeCrop(String crop, String sourceId, String query) {
        if (crop != null && !crop.isBlank()) {
            String c = crop.trim().toLowerCase();
            if (c.contains("李") || c.contains("plum")) return "plum";
            if (c.contains("柑") || c.contains("橘") || c.contains("橙") || c.contains("citrus")) return "citrus";
            return c;
        }
        if (query != null && (query.contains("柑橘") || query.contains("橘橙") || query.contains("耙耙柑") || query.contains("脐橙"))) {
            return "citrus";
        }
        // Default active farm domain in FarMap V2 (Wushan Crisp Plum)
        return "plum";
    }

    private boolean isCrossCropLeak(QwenKnowledgeVectorStore.KnowledgeVectorHit hit, String targetCrop) {
        if (!"plum".equals(targetCrop)) return false;
        String hay = (str(hit.sourceName) + " " + str(hit.documentTitle) + " " + str(hit.content));
        if (hay.contains("脆李") || hay.contains("李树") || hay.contains("青脆李") || hay.contains("巫山脆李")) {
            return false;
        }
        for (String other : NON_PLUM_CROP_TOKENS) {
            if (hay.contains(other)) return true;
        }
        return false;
    }

    private List<Map<String, Object>> detectAgronomyConflicts(
            List<Map<String, Object>> chunks, String query, String primaryLabelCn) {
        List<Map<String, Object>> conflicts = new ArrayList<>();
        if (chunks == null || chunks.isEmpty()) return conflicts;

        StringBuilder allText = new StringBuilder();
        if (query != null) allText.append(query).append(' ');
        if (primaryLabelCn != null) allText.append(primaryLabelCn).append(' ');
        List<String> limeSulfurDocs = new ArrayList<>();
        List<String> acidOrCopperDocs = new ArrayList<>();
        List<String> beeToxicDocs = new ArrayList<>();
        List<String> chemSprayDocs = new ArrayList<>();
        List<Double> treeKgValues = new ArrayList<>();

        for (Map<String, Object> c : chunks) {
            String title = str(c.get("documentTitle"));
            String content = str(c.get("content")).replaceAll("[∽∞―～]", "~");
            allText.append(title).append(' ').append(content).append('\n');

            if (content.contains("石硫合剂")) limeSulfurDocs.add(title);
            if (containsAny(content, "波尔多液", "铜制剂", "代森锰锌", "吡唑醚菌酯", "机油乳剂", "磷酸二氢钾", "苯醚甲环唑")) {
                acidOrCopperDocs.add(title);
            }
            if (containsAny(content, "吡虫啉", "高效氯氟氰菊酯", "甲氰菊酯", "啶虫脒", "毒死蜱", "阿维菌素")) {
                beeToxicDocs.add(title);
            }
            if (containsAny(content, "倍液", "杀菌", "杀虫", "喷雾", "吡唑醚菌酯", "代森锰锌", "苯醚甲环唑")) {
                chemSprayDocs.add(title);
            }
            Matcher m = KG_PER_TREE_PATTERN.matcher(content);
            while (m.find()) {
                try {
                    double v = Double.parseDouble(m.group(1));
                    if (v >= 0.1 && v <= 50.0) treeKgValues.add(v);
                } catch (NumberFormatException ignored) { }
            }
        }

        String combined = allText.toString();

        // 1. Alkaline lime-sulfur vs acidic/copper/fungicide tank-mix conflict
        if (!limeSulfurDocs.isEmpty() && !acidOrCopperDocs.isEmpty()) {
            conflicts.add(conflictItem(
                    "TANK_MIX_CONFLICT", "HIGH",
                    "检测到药剂混配禁忌（石硫合剂 vs 常规杀菌/叶面肥）",
                    "命中的规范同时提及强碱性石硫合剂与酸性/常规杀菌剂或叶面肥，田间作业严禁混配，两者喷施需间隔 10~15 天以上，避免产生药害或失效。",
                    mergeDistinct(limeSulfurDocs, acidOrCopperDocs)
            ));
        }

        // 2. Bloom stage vs bee-toxic insecticide conflict
        if (containsAny(combined, "盛花期", "初花期", "花期") && !beeToxicDocs.isEmpty()) {
            conflicts.add(conflictItem(
                    "BLOOM_SPRAY_HAZARD", "HIGH",
                    "花期施药安全红线提醒",
                    "当前检索涉及花期与杀虫剂方案，脆李盛花期严禁喷施对蜜蜂高毒的菊酯类/新烟碱类杀虫剂，以免影响授粉坐果，建议延至谢花 80% 后施药。",
                    mergeDistinct(beeToxicDocs, List.of())
            ));
        }

        // 3. Harvest stage vs chemical spray PHI reminder
        if ((query != null && query.contains("采收")) && !chemSprayDocs.isEmpty()) {
            conflicts.add(conflictItem(
                    "PRE_HARVEST_PHI", "WARN",
                    "采收期安全间隔期（PHI）校验",
                    "检索结果包含化学药剂防治条款，采收前 14~21 天内严禁喷施化学农药，请优先采用物理诱杀或采后清园方案以防农残超标。",
                    mergeDistinct(chemSprayDocs, List.of())
            ));
        }

        // 4. Cross-chunk per-tree dosage divergence
        if (treeKgValues.size() >= 2) {
            double min = Collections.min(treeKgValues);
            double max = Collections.max(treeKgValues);
            if (min > 0 && (max / min) >= 3.0) {
                conflicts.add(conflictItem(
                        "DOSAGE_SPREAD", "INFO",
                        "不同规范单株施肥量存在跨度（" + min + "~" + max + " kg/株）",
                        "命中的多篇文档因有机肥与复合肥品类、树龄（幼树 vs 投产树）及土壤类型（紫色土 vs 黄泥土）不同存在用量差异，请以对应土壤配方行与树龄为准。",
                        List.of()
                ));
            }
        }
        return conflicts;
    }

    private Map<String, Object> conflictItem(String code, String severity, String title, String detail, List<String> sources) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("severity", severity);
        m.put("title", title);
        m.put("detail", detail);
        m.put("sources", sources);
        return m;
    }

    private List<String> mergeDistinct(List<String> a, List<String> b) {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String s : a) if (s != null && !s.isBlank()) set.add(s);
        for (String s : b) if (s != null && !s.isBlank()) set.add(s);
        return new ArrayList<>(set).subList(0, Math.min(3, set.size()));
    }

    private boolean containsAny(String hay, String... needles) {
        for (String n : needles) {
            if (hay.contains(n)) return true;
        }
        return false;
    }

    private int estimateTokens(String text) {
        if (text == null || text.isBlank()) return 0;
        int cjk = 0;
        int ascii = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch >= 0x4E00 && ch <= 0x9FFF) cjk++;
            else if (!Character.isWhitespace(ch)) ascii++;
        }
        return Math.max(1, (int) Math.ceil(cjk * 0.65 + ascii * 0.28));
    }

    private Set<String> build4Grams(String text) {
        if (text == null) return Set.of();
        String norm = text.replaceAll("[\\s，,。！？；;：:（）()\\[\\]\"'“”]", "");
        if (norm.length() < 4) return Set.of(norm);
        Set<String> set = new HashSet<>();
        int cap = Math.min(norm.length() - 3, 240);
        for (int i = 0; i < cap; i++) {
            set.add(norm.substring(i, i + 4));
        }
        return set;
    }

    private boolean isNearDuplicate(Set<String> candidate, List<Set<String>> keptList) {
        if (candidate.isEmpty()) return false;
        for (Set<String> existing : keptList) {
            if (existing.isEmpty()) continue;
            int inter = 0;
            for (String g : candidate) {
                if (existing.contains(g)) inter++;
            }
            int union = candidate.size() + existing.size() - inter;
            if (union > 0 && ((double) inter / union) >= 0.72) {
                return true;
            }
        }
        return false;
    }

    private List<Float> embedMultimodal(String text, String imageDataUrl) throws Exception {
        if (bailianApiKey == null || bailianApiKey.isBlank()) return null;
        String endpoint = resolveDashscopeMultimodalEndpoint(bailianBaseUrl);

        Map<String, Object> contentItem = new LinkedHashMap<>();
        if (imageDataUrl != null && !imageDataUrl.isBlank()) contentItem.put("image", imageDataUrl);
        if (text != null && !text.isBlank()) contentItem.put("text", text);
        if (contentItem.isEmpty()) return null;

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", VISION_MODEL);
        body.put("input", Map.of("contents", List.of(contentItem)));
        body.put("parameters", Map.of("dimension", VISION_DIM));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(12))
                .header("Authorization", "Bearer " + bailianApiKey.trim())
                .header("Content-Type", "application/json")
                .header("User-Agent", "Mozilla/5.0 (compatible; Google-Agent; +https://developers.google.com/crawling/docs/crawlers-fetchers/google-agent)")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();

        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            log.warn("Bailian multimodal embedding HTTP {}: {}", response.statusCode(),
                    response.body() == null ? "" : response.body().substring(0, Math.min(240, response.body().length())));
            return null;
        }
        JsonNode root = mapper.readTree(response.body());
        JsonNode embNode = root.path("output").path("embeddings");
        if (!embNode.isArray() || embNode.isEmpty()) return null;
        JsonNode vecNode = embNode.get(0).path("embedding");
        if (!vecNode.isArray() || vecNode.size() != VISION_DIM) return null;

        double normSq = 0.0;
        double[] raw = new double[VISION_DIM];
        for (int i = 0; i < VISION_DIM; i++) {
            raw[i] = vecNode.get(i).asDouble();
            normSq += raw[i] * raw[i];
        }
        double norm = Math.sqrt(normSq);
        if (norm <= 0 || !Double.isFinite(norm)) return null;
        List<Float> normalized = new ArrayList<>(VISION_DIM);
        for (int i = 0; i < VISION_DIM; i++) normalized.add((float) (raw[i] / norm));
        return normalized;
    }

    private String resolveDashscopeMultimodalEndpoint(String base) {
        String root = (base == null || base.isBlank())
                ? "https://dashscope.aliyuncs.com"
                : base.trim().replaceAll("/+$", "");
        int idx = root.indexOf("/compatible-mode");
        if (idx > 0) root = root.substring(0, idx);
        int idxApi = root.indexOf("/api/v1");
        if (idxApi > 0) root = root.substring(0, idxApi);
        return root + "/api/v1/services/embeddings/multimodal-embedding/multimodal-embedding";
    }

    private List<Map<String, Object>> searchReferenceVectors(List<Float> vector, String refType, int topK) {
        SearchParam.Builder builder = SearchParam.newBuilder()
                .withCollectionName(REF_COLLECTION)
                .withMetricType(MetricType.COSINE)
                .withTopK(topK)
                .withVectors(List.of(vector))
                .withVectorFieldName("embedding")
                .withOutFields(REF_FIELDS);
        if (refType != null && !refType.isBlank() && !"ALL".equalsIgnoreCase(refType)) {
            builder.withExpr("ref_type == \"" + refType.toUpperCase().replace("\"", "") + "\"");
        }
        R<SearchResults> res = milvus.search(builder.build());
        if (res == null || res.getStatus() != R.Status.Success.getCode() || res.getData() == null) {
            return List.of();
        }
        SearchResultsWrapper wrapper = new SearchResultsWrapper(res.getData().getResults());
        List<SearchResultsWrapper.IDScore> idScores = wrapper.getIDScore(0);
        List<Map<String, Object>> list = new ArrayList<>();
        for (int i = 0; i < idScores.size(); i++) {
            SearchResultsWrapper.IDScore s = idScores.get(i);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("refId", fieldVal(wrapper, "ref_id", i, s.getStrID()));
            row.put("crop", fieldVal(wrapper, "crop", i, "plum"));
            row.put("refType", fieldVal(wrapper, "ref_type", i, "DISEASE"));
            row.put("stageCode", fieldVal(wrapper, "stage_code", i, ""));
            row.put("diseaseKey", fieldVal(wrapper, "disease_key", i, ""));
            row.put("labelCn", fieldVal(wrapper, "label_cn", i, ""));
            row.put("sourceSubdir", fieldVal(wrapper, "source_subdir", i, ""));
            row.put("fileName", fieldVal(wrapper, "file_name", i, ""));
            row.put("imageUrl", fieldVal(wrapper, "image_url", i, ""));
            row.put("score", Math.round(s.getScore() * 10000.0) / 10000.0);
            list.add(row);
        }
        return list;
    }

    private List<Map<String, Object>> fallbackReferenceByKeyword(String keyword, String refType, int limit) {
        if (milvus == null) return List.of();
        String expr = "crop == \"plum\"";
        if (refType != null && !refType.isBlank() && !"ALL".equalsIgnoreCase(refType)) {
            expr += " && ref_type == \"" + refType.toUpperCase().replace("\"", "") + "\"";
        }
        R<QueryResults> res = milvus.query(QueryParam.newBuilder()
                .withCollectionName(REF_COLLECTION)
                .withExpr(expr)
                .withOutFields(REF_FIELDS)
                .withLimit(100L)
                .build());
        if (res == null || res.getStatus() != R.Status.Success.getCode() || res.getData() == null) {
            return List.of();
        }
        QueryResultsWrapper wrapper = new QueryResultsWrapper(res.getData());
        List<QueryResultsWrapper.RowRecord> records = wrapper.getRowRecords();
        String q = keyword == null ? "" : keyword.trim().toLowerCase();
        List<Map<String, Object>> matched = new ArrayList<>();
        List<Map<String, Object>> all = new ArrayList<>();
        for (QueryResultsWrapper.RowRecord rec : records) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("refId", str(rec.get("ref_id")));
            row.put("crop", str(rec.get("crop")));
            row.put("refType", str(rec.get("ref_type")));
            row.put("stageCode", str(rec.get("stage_code")));
            row.put("diseaseKey", str(rec.get("disease_key")));
            row.put("labelCn", str(rec.get("label_cn")));
            row.put("sourceSubdir", str(rec.get("source_subdir")));
            row.put("fileName", str(rec.get("file_name")));
            row.put("imageUrl", str(rec.get("image_url")));
            row.put("score", null);
            all.add(row);
            if (!q.isEmpty()) {
                String hay = (row.get("labelCn") + " " + row.get("stageCode") + " " + row.get("diseaseKey") + " " + row.get("sourceSubdir")).toLowerCase();
                String lbl = String.valueOf(row.get("labelCn")).trim().toLowerCase();
                if (hay.contains(q) || (!lbl.isEmpty() && q.contains(lbl))) {
                    matched.add(row);
                }
            }
        }
        List<Map<String, Object>> pick = !q.isEmpty() && !matched.isEmpty() ? matched : (q.isEmpty() ? all : List.of());
        return pick.size() > limit ? pick.subList(0, limit) : pick;
    }

    private void ensureRefCollectionLoaded() {
        if (milvus == null || refCollectionLoaded) return;
        try {
            milvus.loadCollection(LoadCollectionParam.newBuilder().withCollectionName(REF_COLLECTION).build());
            refCollectionLoaded = true;
        } catch (Exception ex) {
            log.debug("Load {} skipped/failed: {}", REF_COLLECTION, ex.getMessage());
        }
    }

    private String buildMatchedSnippet(String content, String query) {
        if (content == null || content.isBlank()) return "";
        String clean = content.replaceAll("\\s+", " ").replaceAll("[∽∞―～]", "~").replace("％", "%").trim();
        String[] sentences = clean.split("(?<=[。！？；;])");
        String[] terms = query == null ? new String[0] : query.trim().split("[\\s,，。；;、/]+");
        for (int i = 0; i < sentences.length; i++) {
            String s = sentences[i].trim();
            for (String t : terms) {
                if (t.length() >= 2 && s.contains(t)) {
                    StringBuilder sb = new StringBuilder(s);
                    if (sb.length() < 55 && i + 1 < sentences.length) {
                        sb.append(sentences[i + 1].trim());
                    }
                    String out = sb.toString().replaceAll("^[，,、。；;：:）)】\\s]+", "").trim();
                    return out.length() > 115 ? out.substring(0, 115) + "…" : out;
                }
            }
        }
        String first = clean.replaceAll("^[，,、。；;：:）)】\\s]+", "").trim();
        return first.length() > 110 ? first.substring(0, 110) + "…" : first;
    }

    private String fieldVal(SearchResultsWrapper wrapper, String name, int idx, String fallback) {
        try {
            List<?> vals = wrapper.getFieldData(name, 0);
            if (vals != null && idx < vals.size() && vals.get(idx) != null) return String.valueOf(vals.get(idx));
        } catch (Exception ignored) { }
        return fallback == null ? "" : fallback;
    }

    private String str(Object v) { return v == null ? "" : String.valueOf(v); }

    private Double toDouble(Object v) {
        if (v instanceof Number n) return n.doubleValue();
        try { return v == null ? null : Double.parseDouble(String.valueOf(v)); } catch (Exception e) { return null; }
    }

    private record CachedEmbedding(List<Float> vector, long createdAtMs) {}
    private record VisualSearchOutcome(List<Map<String, Object>> images, boolean degraded, String degradedReason, boolean cacheHit) {}
}
