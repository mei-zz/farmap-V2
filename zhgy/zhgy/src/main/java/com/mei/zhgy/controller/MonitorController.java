package com.mei.zhgy.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.mei.zhgy.context.BaseContext;
import com.mei.zhgy.result.Result;
import com.mei.zhgy.service.camera.FarmCamera;
import com.mei.zhgy.service.camera.FarmCameraService;
import com.mei.zhgy.service.camera.HikCameraPreviewService;
import com.mei.zhgy.service.camera.CameraSnapshotProvider;
import com.mei.zhgy.service.field.FieldAccessException;
import com.mei.zhgy.service.storage.TencentCosStorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

@RestController
@Slf4j
@RequestMapping("/monitor")
public class MonitorController {

    private final HikCameraPreviewService previews;
    private final FarmCameraService farmCameraService;
    private final TencentCosStorageService tencentCosStorageService;
    private final CameraSnapshotProvider snapshotProvider;

    public MonitorController(FarmCameraService farmCameraService, TencentCosStorageService tencentCosStorageService, CameraSnapshotProvider snapshotProvider, HikCameraPreviewService previews) {
        this.previews = previews;
        this.farmCameraService = farmCameraService;
        this.tencentCosStorageService = tencentCosStorageService;
        this.snapshotProvider = snapshotProvider;
    }

    /**
     * 获取监控 accesstoken
     */
    @GetMapping("/get-accesstoken")
    public Result<Map<String, Object>> getAccessToken() {
        try {
            return Result.success(previews.token());
        } catch (RuntimeException failure) {
            return Result.error("获取访问令牌失败");
        }
    }

    @GetMapping("/preview")
    public Result<JsonNode> getPreviewUrl(@RequestParam String accessToken, @RequestParam String deviceSerial) {
        try {
            return Result.success(previews.preview(accessToken, deviceSerial));
        } catch (RuntimeException failure) {
            return Result.error("获取预览地址失败");
        }
    }

    /**
     * Captures one still image from an authenticated, farm-owned camera and
     * stores it in the same upload boundary used by Diagnosis.  The browser
     * never receives or needs a Hikvision secret/token for this operation.
     */
    @PostMapping("/capture")
    public ResponseEntity<Result<Map<String, Object>>> capture(@RequestBody CameraCaptureRequest request) {
        Long actorId = BaseContext.getCurrentId();
        if (actorId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Result.error("用户未登录"));
        }
        if (request == null || request.cameraId() == null || request.cameraId().isBlank()) {
            return ResponseEntity.badRequest().body(Result.error("cameraId 不能为空"));
        }

        FarmCamera camera;
        try {
            camera = farmCameraService.get(request.cameraId(), actorId);
        } catch (FieldAccessException error) {
            return ResponseEntity.status(error.getHttpStatus()).body(Result.error(error.getCode() + ": " + error.getMessage()));
        }

        try {
            CameraSnapshotProvider.Snapshot snapshot = snapshotProvider.capture(request.cameraId(), actorId, request.channelNo(), request.quality());
            Map<String, Object> result = new HashMap<>();
            result.put("cameraId", camera.cameraId());
            result.put("serial", camera.serial());
            result.put("cameraName", camera.name());
            result.put("farmId", camera.farmId());
            result.put("fieldId", camera.fieldId());
            result.put("fieldName", camera.fieldName());
            result.put("pointId", camera.pointId());
            result.put("source", snapshot.source());
            result.put("capturedAt", snapshot.capturedAt());
            result.put("imageUrl", snapshot.imageUrl());
            return ResponseEntity.ok(Result.success(result));
        } catch (CameraSnapshotProvider.CaptureRateLimitException error) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Result.error(error.getMessage()));
        } catch (FieldAccessException error) {
            return ResponseEntity.status(error.getHttpStatus()).body(Result.error(error.getCode() + ": " + error.getMessage()));
        } catch (IllegalStateException error) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Result.error(error.getMessage()));
        }
    }

    /**
     * Uploads a frame selected by the user from a browser camera tab. This is
     * the supported path for cameras whose vendor UI only offers local
     * download and has no remote still-capture API.
     */
    @PostMapping(value = "/upload-frame", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Result<Map<String, Object>>> uploadBrowserFrame(
            @RequestParam String cameraId,
            @RequestPart("file") MultipartFile file) {
        Long actorId = BaseContext.getCurrentId();
        if (actorId == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Result.error("用户未登录"));
        if (cameraId == null || cameraId.isBlank()) return ResponseEntity.badRequest().body(Result.error("cameraId 不能为空"));

        FarmCamera camera;
        try {
            camera = farmCameraService.get(cameraId, actorId);
            TencentCosStorageService.UploadResult stored = tencentCosStorageService.upload(file, camera);
            Map<String, Object> result = new HashMap<>();
            result.put("cameraId", camera.cameraId());
            result.put("serial", camera.serial());
            result.put("cameraName", camera.name());
            result.put("farmId", camera.farmId());
            result.put("fieldId", camera.fieldId());
            result.put("fieldName", camera.fieldName());
            result.put("pointId", camera.pointId());
            result.put("source", "BROWSER_MONITOR_FRAME_COS");
            result.put("objectKey", stored.objectKey());
            String capturedAt = Instant.now().toString();
            result.put("capturedAt", capturedAt);
            result.put("imageUrl", stored.url());
            snapshotProvider.rememberBrowserFrame(camera, stored.url(), capturedAt);
            return ResponseEntity.ok(Result.success(result));
        } catch (FieldAccessException error) {
            return ResponseEntity.status(error.getHttpStatus()).body(Result.error(error.getCode() + ": " + error.getMessage()));
        } catch (IllegalArgumentException error) {
            return ResponseEntity.unprocessableEntity().body(Result.error(error.getMessage()));
        } catch (IllegalStateException error) {
            log.warn("浏览器监控画面上传不可用，cameraId={}, reason={}", cameraId, error.getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Result.error(error.getMessage()));
        } catch (Exception error) {
            log.error("浏览器监控画面上传失败，cameraId={}", cameraId, error);
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Result.error("监控画面上传失败，请稍后重试"));
        }
    }

    public record CameraCaptureRequest(String cameraId, Integer channelNo, Integer quality) {}
}
