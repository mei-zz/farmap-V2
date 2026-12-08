package com.mei.zhgy.controller;

import com.mei.zhgy.context.BaseContext;
import com.mei.zhgy.result.Result;
import com.mei.zhgy.service.docupload.UserDocumentIngestionService;
import com.mei.zhgy.service.docupload.UserDocumentSseHub;
import com.mei.zhgy.service.knowledge.KnowledgeBackendException;
import com.mei.zhgy.service.storage.TencentCosStorageService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Authenticated Agent Document Upload, Dual-Lane Processing, SSE Status Push,
 * Downgrade-to-Session, and Cascading Delete API (/api/v2/agentd/uploads/**).
 */
@RestController
@RequestMapping("/api/v2/agentd/uploads")
public class UserDocumentUploadController {
    private final UserDocumentIngestionService ingestionService;
    private final UserDocumentSseHub sseHub;
    private final TencentCosStorageService cosStorage;

    public UserDocumentUploadController(
            UserDocumentIngestionService ingestionService,
            UserDocumentSseHub sseHub,
            TencentCosStorageService cosStorage) {
        this.ingestionService = ingestionService;
        this.sseHub = sseHub;
        this.cosStorage = cosStorage;
    }

    @PostMapping("/init")
    public Result<Map<String, Object>> initUpload(@RequestBody UserDocumentIngestionService.InitUploadRequest request) {
        return Result.success(ingestionService.initUpload(requireActor(), request));
    }

    @PutMapping(value = "/{docId}/parts/{partNumber}", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public Result<Map<String, Object>> uploadPartBytes(
            @PathVariable String docId,
            @PathVariable int partNumber,
            @RequestBody byte[] bytes) {
        return Result.success(ingestionService.uploadPart(requireActor(), docId, partNumber, bytes));
    }

    @PostMapping(value = "/{docId}/parts/{partNumber}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<Map<String, Object>> uploadPartMultipart(
            @PathVariable String docId,
            @PathVariable int partNumber,
            @RequestParam("file") MultipartFile file) throws IOException {
        return Result.success(ingestionService.uploadPart(requireActor(), docId, partNumber, file.getBytes()));
    }

    @PutMapping(value = "/{docId}/direct", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public Result<Map<String, Object>> uploadDirectBytes(
            @PathVariable String docId,
            @RequestBody byte[] bytes) {
        return Result.success(ingestionService.uploadSingleDirectRelay(requireActor(), docId, bytes));
    }

    @PostMapping(value = "/{docId}/direct", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<Map<String, Object>> uploadDirectMultipart(
            @PathVariable String docId,
            @RequestParam("file") MultipartFile file) throws IOException {
        return Result.success(ingestionService.uploadSingleDirectRelay(requireActor(), docId, file.getBytes()));
    }

    @PostMapping("/{docId}/complete")
    public Result<Map<String, Object>> completeUpload(
            @PathVariable String docId,
            @RequestBody(required = false) UserDocumentIngestionService.CompleteUploadRequest request) {
        return Result.success(ingestionService.completeUpload(requireActor(), docId, request));
    }

    @GetMapping
    public Result<List<Map<String, Object>>> listDocuments(
            @RequestParam(required = false) String track,
            @RequestParam(required = false) String sessionId) {
        return Result.success(ingestionService.listDocuments(requireActor(), track, sessionId));
    }

    @GetMapping("/{docId}")
    public Result<Map<String, Object>> getDocumentDetail(@PathVariable String docId) {
        return Result.success(ingestionService.getDocumentDetail(requireActor(), docId));
    }

    public record DowngradeRequest(String sessionId) {}

    @PostMapping("/{docId}/downgrade-to-session")
    public Result<Map<String, Object>> downgradeToSession(
            @PathVariable String docId,
            @RequestBody(required = false) DowngradeRequest request) {
        return Result.success(ingestionService.downgradeToSession(
                requireActor(), docId, request == null ? null : request.sessionId()));
    }

    @DeleteMapping("/{docId}")
    public Result<Map<String, Object>> deleteDocument(@PathVariable String docId) {
        return Result.success(ingestionService.deleteDocument(requireActor(), docId));
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events() {
        return sseHub.subscribe(requireActor());
    }

    /**
     * Local fallback blob reader used ONLY when Tencent COS is disabled in offline/test environments.
     * Enforces strict owner-prefix isolation.
     */
    @GetMapping("/media-blob")
    public ResponseEntity<byte[]> readLocalMediaBlob(@RequestParam("key") String key) throws IOException {
        Long actor = requireActor();
        if (key == null || (!key.startsWith("users/" + actor + "/") && !key.startsWith("ephemeral/" + actor + "/"))) {
            return ResponseEntity.status(403).build();
        }
        byte[] bytes = cosStorage.getObjectBytes(key, UserDocumentIngestionService.MAX_FILE_BYTES);
        String contentType = key.endsWith(".jpg") || key.endsWith(".jpeg") ? "image/jpeg"
                : key.endsWith(".png") ? "image/png"
                : key.endsWith(".pdf") ? "application/pdf"
                : "application/octet-stream";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, contentType)
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=600")
                .body(bytes);
    }

    @ExceptionHandler(KnowledgeBackendException.class)
    public ResponseEntity<Map<String, Object>> handleKnowledgeError(KnowledgeBackendException ex) {
        int status = switch (ex.getCode() == null ? "" : ex.getCode()) {
            case "VALIDATION_FAILED" -> 400;
            case "FORBIDDEN" -> 403;
            case "NOT_FOUND", "DOCUMENT_NOT_FOUND" -> 404;
            case "CONFLICT", "DOCUMENT_DELETING" -> 409;
            default -> 500;
        };
        return ResponseEntity.status(status).body(Map.of(
                "code", ex.getCode() == null ? "DOCUMENT_ERROR" : ex.getCode(),
                "message", ex.getMessage() == null ? "文档处理失败" : ex.getMessage(),
                "timestamp", Instant.now().toString()
        ));
    }

    private Long requireActor() {
        Long id = BaseContext.getCurrentId();
        if (id == null || id <= 0) throw KnowledgeBackendException.forbidden(null);
        return id;
    }
}
