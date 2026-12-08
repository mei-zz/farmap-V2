package com.mei.zhgy.controller;

import com.mei.zhgy.context.BaseContext;
import com.mei.zhgy.result.Result;
import com.mei.zhgy.service.knowledge.KnowledgeBackendException;
import com.mei.zhgy.service.knowledge.AgronomyOntologyGraphService;
import com.mei.zhgy.service.knowledge.MultimodalKnowledgeSearchService;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Unified Multimodal Knowledge RAG endpoint (Text->Image, Image->Image, Image->Text, Hybrid). */
@RestController
@RequestMapping("/api/knowledge")
public class MultimodalKnowledgeController {
    private final MultimodalKnowledgeSearchService service;
    private final AgronomyOntologyGraphService ontology;

    public MultimodalKnowledgeController(MultimodalKnowledgeSearchService service, AgronomyOntologyGraphService ontology) {
        this.service = service;
        this.ontology = ontology;
    }

    @PostMapping("/multimodal-search")
    public Result<Map<String, Object>> multimodalSearch(@RequestBody(required = false) Map<String, Object> body) {
        Long actor = BaseContext.getCurrentId();
        if (actor == null) throw KnowledgeBackendException.forbidden(null);
        String query = body == null ? null : str(body.get("query"));
        String imageBase64 = body == null ? null : str(body.get("imageBase64"));
        String refType = body == null ? null : str(body.get("refType"));
        String sourceId = body == null ? null : str(body.get("sourceId"));
        String crop = body == null ? null : str(body.get("crop"));
        String sessionId = body == null ? null : str(body.get("sessionId"));
        int topKImages = body != null && body.get("topKImages") instanceof Number n ? n.intValue() : 6;
        int topKChunks = body != null && body.get("topKChunks") instanceof Number n ? n.intValue() : 6;
        int maxContextTokens = body != null && body.get("maxContextTokens") instanceof Number n ? n.intValue() : 2000;
        int maxChunksPerDocument = body != null && body.get("maxChunksPerDocument") instanceof Number n ? n.intValue() : 2;
        boolean includeChunks = !(body != null && Boolean.FALSE.equals(body.get("includeChunks")));
        if ((query == null || query.isBlank()) && (imageBase64 == null || imageBase64.isBlank())) {
            throw KnowledgeBackendException.validation("请提供检索关键词或上传图片");
        }
        return Result.success(service.search(
                actor, query, imageBase64, refType, topKImages, topKChunks, includeChunks,
                sourceId, crop, maxContextTokens, maxChunksPerDocument, sessionId));
    }

    @GetMapping("/reference-images")
    public Result<List<Map<String, Object>>> referenceImages(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String refType,
            @RequestParam(required = false, defaultValue = "6") int limit) {
        Long actor = BaseContext.getCurrentId();
        if (actor == null) throw KnowledgeBackendException.forbidden(null);
        return Result.success(service.listReferenceImages(keyword, refType, limit));
    }

    @GetMapping("/ontology-graph")
    public Result<Map<String, Object>> ontologyGraph(@RequestParam(required = false) String sourceId) {
        Long actor = BaseContext.getCurrentId();
        if (actor == null) throw KnowledgeBackendException.forbidden(null);
        return Result.success(ontology.buildOntologyGraph(sourceId, actor));
    }

    private String str(Object v) { return v == null ? null : String.valueOf(v); }
}
