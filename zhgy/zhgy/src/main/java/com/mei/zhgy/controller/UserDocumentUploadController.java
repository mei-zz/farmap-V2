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

    @PostMapping("/{docId}/retry-ocr")
    public Result<Map<String, Object>> retryOcr(@PathVariable String docId) {
        return Result.success(ingestionService.retryOcr(requireActor(), docId));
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
     * Supports short-lived HMAC-SHA256 query signature (?key=...&uid=...&exp=...&sig=...) so browser
     * <img> tags render cleanly without custom JWT headers, while enforcing strict owner-prefix isolation.
     */
    @GetMapping("/media-blob")
    public ResponseEntity<byte[]> readLocalMediaBlob(
            @RequestParam("key") String key,
            @RequestParam(value = "uid", required = false) Long uid,
            @RequestParam(value = "exp", required = false) Long exp,
            @RequestParam(value = "sig", required = false) String sig) throws IOException {
        if (key == null || key.isBlank() || key.contains("..")) {
            return ResponseEntity.status(403).build();
        }
        String cleanKey = key.startsWith("/") ? key.substring(1) : key;
        boolean authorized = false;
        if (uid != null && exp != null && sig != null && !sig.isBlank()) {
            authorized = cosStorage.verifyLocalBlobSignature(cleanKey, uid, exp, sig);
        } else {
            Long actor = BaseContext.getCurrentId();
            if (actor != null && actor > 0
                    && (cleanKey.startsWith("users/" + actor + "/") || cleanKey.startsWith("ephemeral/" + actor + "/"))) {
                authorized = true;
            }
        }
        if (!authorized) {
            return ResponseEntity.status(403).build();
        }
        if (cosStorage.headObjectContentLength(cleanKey) <= 0) {
            return ResponseEntity.status(404).build();
        }
        byte[] bytes = cosStorage.getObjectBytes(cleanKey, UserDocumentIngestionService.MAX_FILE_BYTES);
        String lower = cleanKey.toLowerCase();
        String contentType = lower.endsWith(".jpg") || lower.endsWith(".jpeg") ? "image/jpeg"
                : lower.endsWith(".png") ? "image/png"
                : lower.endsWith(".webp") ? "image/webp"
                : lower.endsWith(".pdf") ? "application/pdf"
                : lower.endsWith(".md") || lower.endsWith(".txt") ? "text/plain; charset=utf-8"
                : "application/octet-stream";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, contentType)
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=600")
                .body(bytes);
    }

    @ExceptionHandler(KnowledgeBackendException.class)
    public ResponseEntity<Map<String, Object>> handleKnowledgeError(KnowledgeBackendException ex) {
        int status = switch (ex.getCode() == null ? "" : ex.getCode()) {
            case "VALIDATION_FAILED", "INVALID_REQUEST" -> 400;
            case "FORBIDDEN" -> 403;
            case "NOT_FOUND", "DOCUMENT_NOT_FOUND", "USER_DOC_NOT_FOUND" -> 404;
            case "CONFLICT", "DOCUMENT_DELETING" -> 409;
            case "KNOWLEDGE_PERSISTENCE_UNAVAILABLE" -> 503;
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
