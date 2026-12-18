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

import javax.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@Slf4j
@RequestMapping("/monitor")
public class MonitorController {

    private final HikCameraPreviewService previews;
    private final FarmCameraService farmCameraService;
    private final TencentCosStorageService tencentCosStorageService;
    private final CameraSnapshotProvider snapshotProvider;
    private final Map<String, LiveSession> liveSessions = new ConcurrentHashMap<>();
    private static final long LIVE_SESSION_TTL_MS = 10 * 60 * 1000L;

    private record LiveSession(String serial, String vendorUrl, long expiresAt) {}

    public MonitorController(FarmCameraService farmCameraService, TencentCosStorageService tencentCosStorageService, CameraSnapshotProvider snapshotProvider, HikCameraPreviewService previews) {
        this.previews = previews;
        this.farmCameraService = farmCameraService;
        this.tencentCosStorageService = tencentCosStorageService;
        this.snapshotProvider = snapshotProvider;
    }

    /**
     * 获取监控 accesstoken（保留旧接口兼容；新播放链路不再把令牌下发到浏览器）。
     */
    @GetMapping("/get-accesstoken")
    public Result<Map<String, Object>> getAccessToken() {
        try {
            return Result.success(previews.token());
        } catch (RuntimeException failure) {
            return Result.error("获取访问令牌失败");
        }
    }

    /**
     * 旧预览接口兼容：不再把海康 accessToken 暴露给前端，改为返回短期、无令牌的参数化播放页。
     */
    @GetMapping("/preview")
    public Result<Map<String, Object>> getPreviewUrl(@RequestParam(required = false) String accessToken, @RequestParam String deviceSerial) {
        Long actorId = BaseContext.getCurrentId();
        if (actorId == null) return Result.error("用户未登录");
        try {
            Map<String, String> links = createLiveLinks(deviceSerial, actorId);
            Map<String, Object> inner = new LinkedHashMap<>();
            inner.put("previewUrl", links.get("previewUrl"));
            if (links.get("playbackUrl") != null) inner.put("playbackUrl", links.get("playbackUrl"));
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("code", "200");
            envelope.put("msg", "success");
            envelope.put("data", inner);
            return Result.success(envelope);
        } catch (RuntimeException failure) {
            return Result.error("获取预览地址失败");
        }
    }

    /** 返回不含任何令牌参数的站内播放页地址。 */
    @GetMapping("/preview-session")
    public ResponseEntity<Result<Map<String, Object>>> previewSession(@RequestParam String deviceSerial) {
        Long actorId = BaseContext.getCurrentId();
        if (actorId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Result.error("用户未登录"));
        }
        try {
            Map<String, String> links = createLiveLinks(deviceSerial, actorId);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("previewUrl", links.get("previewUrl"));
            if (links.get("playbackUrl") != null) payload.put("playbackUrl", links.get("playbackUrl"));
            return ResponseEntity.ok(Result.success(payload));
        } catch (FieldAccessException error) {
            return ResponseEntity.status(error.getHttpStatus()).body(Result.error(error.getCode() + ": " + error.getMessage()));
        } catch (RuntimeException failure) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Result.error("实时视频暂不可用，请稍后重试"));
        }
    }

    private Map<String, String> createLiveLinks(String deviceSerial, Long actorId) {
        FarmCamera camera = farmCameraService.getBySerial(deviceSerial, actorId);
        Map<String, String> vendorLinks = previews.liveLinks(camera.serial());
        cleanupExpiredSessions();
        Map<String, String> out = new LinkedHashMap<>();
        out.put("previewUrl", "/monitor/live/" + registerLiveSession(camera.serial(), vendorLinks.get("previewUrl")));
        String playback = vendorLinks.get("playbackUrl");
        if (playback != null && !playback.isBlank()) {
            out.put("playbackUrl", "/monitor/live/" + registerLiveSession(camera.serial(), playback));
        }
        return out;
    }

    private String registerLiveSession(String serial, String vendorUrl) {
        String sessionId = UUID.randomUUID().toString().replace("-", "");
        liveSessions.put(sessionId, new LiveSession(serial, vendorUrl, System.currentTimeMillis() + LIVE_SESSION_TTL_MS));
        return sessionId;
    }

    private void cleanupExpiredSessions() {
        long now = System.currentTimeMillis();
        liveSessions.entrySet().removeIf(entry -> entry.getValue().expiresAt() < now);
    }

    /**
     * Same-origin proxy for the EZUIKit decoder assets. Browsers reject cross-origin
     * Worker scripts, so decoderPath must stay on our own origin for LIVE playback.
     */
    @GetMapping("/live-assets/**")
    public ResponseEntity<byte[]> liveAsset(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String marker = "/live-assets/";
        int index = uri.indexOf(marker);
        if (index < 0) return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        String path = uri.substring(index + marker.length());
        while (path.startsWith("/")) path = path.substring(1);
        if (path.isBlank() || path.contains("..") || !path.matches("[A-Za-z0-9._/-]+")) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }
        HttpURLConnection connection = null;
        try {
            String target = "https://open.ys7.com/assets/ezuikit_v3.6/" + path;
            String query = request.getQueryString();
            if (query != null && !query.isBlank()) target = target + "?" + query;
            connection = (HttpURLConnection) URI.create(target).toURL().openConnection();
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("User-Agent", "Mozilla/5.0");
            connection.setRequestProperty("Accept", "*/*");
            int status = connection.getResponseCode();
            if (status != 200) return ResponseEntity.status(status >= 400 && status < 500 ? status : HttpStatus.BAD_GATEWAY.value()).build();
            String contentType = connection.getContentType();
            MediaType mediaType = MediaType.APPLICATION_OCTET_STREAM;
            try { if (contentType != null && !contentType.isBlank()) mediaType = MediaType.parseMediaType(contentType); } catch (RuntimeException ignored) {}
            byte[] bytes;
            try (InputStream input = connection.getInputStream()) {
                bytes = input.readAllBytes();
            }
            return ResponseEntity.ok()
                    .contentType(mediaType)
                    .header("Cache-Control", "public, max-age=86400")
                    .body(bytes);
        } catch (Exception failure) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /**
     * 站内自托管播放页：令牌只在服务端生成页面时注入 SDK 初始化参数，
     * 浏览器地址栏与 iframe URL 不出现 accessToken 等令牌字段。
     */
    @GetMapping(value = "/live/{sessionId}", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> livePage(@PathVariable String sessionId) {
        cleanupExpiredSessions();
        LiveSession session = liveSessions.get(sessionId);
        if (session == null) {
            return ResponseEntity.status(HttpStatus.GONE)
                    .contentType(MediaType.TEXT_HTML)
                    .body("<!doctype html><html lang=\"zh-CN\"><meta charset=\"utf-8\"><body style=\"margin:0;display:grid;place-items:center;height:100vh;background:#0f1b16;color:#fcfbf8;font:14px system-ui\">播放会话已过期，请返回页面重新连接实时画面。</body></html>");
        }
        String page = buildLivePlayerHtml(session.vendorUrl());
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(page);
    }

    private String buildLivePlayerHtml(String vendorUrl) {
        String playUrl = "";
        String accessToken = "";
        try {
            URI uri = URI.create(vendorUrl);
            String query = uri.getRawQuery();
            if (query != null) {
                for (String pair : query.split("&")) {
                    int idx = pair.indexOf('=');
                    if (idx <= 0) continue;
                    String key = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8);
                    String value = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
                    if ("url".equals(key)) playUrl = value;
                    if ("accessToken".equals(key)) accessToken = value;
                }
            }
        } catch (RuntimeException ignored) {}
        if (playUrl.isBlank() || accessToken.isBlank()) {
            return "<!doctype html><html lang=\"zh-CN\"><meta charset=\"utf-8\"><body style=\"margin:0;display:grid;place-items:center;height:100vh;background:#0f1b16;color:#fcfbf8;font:14px system-ui\">暂时无法解析实时视频地址，请返回页面重试。</body></html>";
        }
        String safePlayUrl = jsString(playUrl);
        String safeToken = jsString(accessToken);
        return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"/>"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"/>"
                + "<style>html,body{margin:0;width:100%;height:100%;background:#0f1b16;overflow:hidden;font-family:system-ui,sans-serif}"
                + "#player{width:100%;height:100%}#live-status{position:absolute;inset:0;display:flex;align-items:center;justify-content:center;"
                + "color:#fcfbf8;font-size:12px;text-align:center;padding:12px;box-sizing:border-box;background:#0f1b16;z-index:2}"
                + "#live-status.is-hidden{display:none}#live-status button{margin-left:8px;border:1px solid rgba(252,251,248,.45);"
                + "background:transparent;color:#fcfbf8;border-radius:6px;padding:3px 8px;cursor:pointer;font-size:12px}</style></head><body>"
                + "<div id=\"player\"></div><div id=\"live-status\">正在连接实时画面…</div>"
                + "<script src=\"https://open.ys7.com/assets/ezuikit_v3.6/ezuikit.js\"></script>"
                + "<script>(function(){var playUrl=" + safePlayUrl + ";var token=" + safeToken + ";"
                + "var statusEl=document.getElementById('live-status');var host=document.getElementById('player');"
                + "function showError(msg){statusEl.classList.remove('is-hidden');statusEl.innerHTML=String(msg)+' <button type=\"button\" onclick=\"location.reload()\">重试</button>';}"
                + "function start(){if(!window.EZUIKit||!window.EZUIKit.EZUIPlayer){showError('播放组件加载失败，请检查网络后重试');return;}"
                + "var w=host.clientWidth||360;var h=host.clientHeight||200;try{var player=new window.EZUIKit.EZUIPlayer({id:'player',autoplay:true,url:playUrl,accessToken:token,"
                + "decoderPath:'/monitor/live-assets',width:w,height:h,"
                + "handleSuccess:function(){statusEl.classList.add('is-hidden');},"
                + "handleError:function(err){var code=err&&(err.errorCode||err.code);showError('实时画面连接失败'+(code?'（'+code+'）':'')+'，请稍后重试');},"
                + "env:{domain:'https://open.ys7.com'}});window.addEventListener('resize',function(){try{player.changeSize&&player.changeSize(host.clientWidth,host.clientHeight);}catch(e){}});"
                + "}catch(e){showError('播放器初始化失败，请稍后重试');}}"
                + "if(document.readyState==='complete'){start();}else{window.addEventListener('load',start);}"
                + "setTimeout(function(){if(!statusEl.classList.contains('is-hidden')&&statusEl.textContent.indexOf('失败')<0){statusEl.innerHTML='实时画面加载较慢，请检查摄像头在线状态 <button type=\"button\" onclick=\"location.reload()\">重试</button>';}},20000);"
                + "})();</script></body></html>";
    }

    private String jsString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("<", "\\u003c").replace(">", "\\u003e")
                .replace("\n", "\\n").replace("\r", "\\r").replace("</", "<\\/") + "\"";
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
