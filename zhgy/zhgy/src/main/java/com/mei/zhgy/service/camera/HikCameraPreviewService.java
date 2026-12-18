package com.mei.zhgy.service.camera;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Server-side adapter for the Hikvision cloud token and live-preview APIs.
 * Access tokens stay inside this process and are never sent to the rendering worker.
 */
@Service
public class HikCameraPreviewService {
    private static final String DEFAULT_TOKEN_URL = "https://open.hikyun.com/artemis/oauth/token/v2";
    private static final String DEFAULT_PREVIEW_URL = "https://open.hikyun.com/artemis/api/eits/v1/global/live/video/web";

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String accessKey;
    private final String secretKey;
    private final String productCode;
    private final String projectId;
    private final String tokenUrl;
    private final String previewUrl;
    private Map<String, Object> cachedToken = Map.of();

    public HikCameraPreviewService(
            @Value("${hikyun.access-key:}") String accessKey,
            @Value("${hikyun.secret-key:}") String secretKey,
            @Value("${hikyun.product-code:}") String productCode,
            @Value("${hikyun.project-id:}") String projectId,
            @Value("${hikyun.token-url:" + DEFAULT_TOKEN_URL + "}") String tokenUrl,
            @Value("${hikyun.preview-url:" + DEFAULT_PREVIEW_URL + "}") String previewUrl,
            @Value("${hikyun.connect-timeout-ms:5000}") int connectTimeoutMs,
            @Value("${hikyun.read-timeout-ms:15000}") int readTimeoutMs) {
        this.accessKey = accessKey == null ? "" : accessKey;
        this.secretKey = secretKey == null ? "" : secretKey;
        this.productCode = productCode == null ? "" : productCode;
        this.projectId = projectId == null ? "" : projectId;
        this.tokenUrl = tokenUrl == null || tokenUrl.isBlank() ? DEFAULT_TOKEN_URL : tokenUrl;
        this.previewUrl = previewUrl == null || previewUrl.isBlank() ? DEFAULT_PREVIEW_URL : previewUrl;

        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Math.max(1000, connectTimeoutMs));
        requestFactory.setReadTimeout(Math.max(1000, readTimeoutMs));
        this.restTemplate = new RestTemplate(requestFactory);
    }

    /** Returns the legacy controller shape: camel-case accessToken plus epoch-millis expiresAt. */
    public synchronized Map<String, Object> token() {
        requireConfigured();
        if (cachedToken.get("expiresAt") instanceof Long expiresAt && expiresAt > System.currentTimeMillis() + 30_000) {
            return cachedToken;
        }
        ObjectNode body = objectMapper.createObjectNode();
        body.put("accessKey", accessKey);
        body.put("secretKey", secretKey);
        body.put("productCode", productCode);
        body.put("projectId", projectId);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        try {
            ResponseEntity<String> response = restTemplate.postForEntity(
                    tokenUrl, new HttpEntity<>(body, headers), String.class);
            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                throw new IllegalStateException("获取海康访问令牌失败");
            }
            JsonNode envelope = objectMapper.readTree(response.getBody());
            JsonNode data = envelope.path("data");
            if (!data.isObject()) data = envelope;
            String accessToken = text(data, "access_token", "accessToken");
            if (accessToken.isBlank()) throw new IllegalStateException("获取海康访问令牌失败");

            long expiresIn = integral(data, "expires_in", "expiresIn");
            long expiresAt = expiresIn > 0 ? safeAddMillis(System.currentTimeMillis(), expiresIn) : System.currentTimeMillis();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("accessToken", accessToken);
            result.put("expiresAt", expiresAt);
            cachedToken = Map.copyOf(result);
            return cachedToken;
        } catch (RestClientException | IOException | IllegalArgumentException failure) {
            // Never attach or log the vendor exchange because it can contain credentials.
            throw new IllegalStateException("获取海康访问令牌失败");
        }
    }

    /** Resolves server-side preview links without ever returning the vendor access token to the browser. */
    public Map<String, String> liveLinks(String serial) {
        if (serial == null || serial.isBlank()) throw new IllegalArgumentException("deviceSerial 不能为空");
        Map<String, Object> current = token();
        String accessToken = String.valueOf(current.get("accessToken"));
        JsonNode envelope = preview(accessToken, serial);
        JsonNode data = envelope == null ? null : envelope.path("data");
        String live = data == null ? "" : data.path("previewUrl").asText("");
        String playback = data == null ? "" : data.path("playbackUrl").asText("");
        if (live.isBlank()) throw new IllegalStateException("获取海康预览地址失败");
        Map<String, String> result = new LinkedHashMap<>();
        result.put("previewUrl", live);
        if (!playback.isBlank()) result.put("playbackUrl", playback);
        return result;
    }

    /** Returns the vendor response envelope unchanged, exactly as the existing controller did. */
    public JsonNode preview(String accessToken, String serial) {
        if (accessToken == null || accessToken.isBlank()) throw new IllegalArgumentException("accessToken 不能为空");
        if (serial == null || serial.isBlank()) throw new IllegalArgumentException("deviceSerial 不能为空");

        ObjectNode body = objectMapper.createObjectNode();
        body.putNull("Object");
        body.put("productId", projectId);
        body.put("deviceSerial", serial);
        body.put("channelNo", 1);
        body.put("videoLevel", 2);
        body.put("recordType", 1);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        try {
            URI uri = UriComponentsBuilder.fromHttpUrl(previewUrl)
                    .queryParam("access_token", accessToken)
                    .build()
                    .encode()
                    .toUri();
            ResponseEntity<String> response = restTemplate.postForEntity(uri, new HttpEntity<>(body, headers), String.class);
            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                throw new IllegalStateException("获取海康预览地址失败");
            }
            JsonNode envelope = objectMapper.readTree(response.getBody());
            if (envelope == null || envelope.isNull()) throw new IllegalStateException("获取海康预览地址失败");
            return envelope;
        } catch (RestClientException | IOException | IllegalArgumentException failure) {
            // The preview URI carries the access token in its query string; keep it out of logs and causes.
            throw new IllegalStateException("获取海康预览地址失败");
        }
    }

    private void requireConfigured() {
        if (accessKey.isBlank() || secretKey.isBlank() || productCode.isBlank() || projectId.isBlank()) {
            throw new IllegalStateException("未配置海康云眸预览凭据");
        }
    }

    private static String text(JsonNode node, String... names) {
        if (node == null) return "";
        for (String name : names) {
            JsonNode value = node.get(name);
            if (value != null && value.isTextual() && !value.asText().isBlank()) return value.asText();
        }
        return "";
    }

    private static long integral(JsonNode node, String... names) {
        if (node == null) return 0L;
        for (String name : names) {
            JsonNode value = node.get(name);
            if (value == null) continue;
            if (value.isIntegralNumber() && value.canConvertToLong()) return value.longValue();
            if (value.isTextual()) {
                try {
                    return Long.parseLong(value.asText().trim());
                } catch (NumberFormatException ignored) {
                    // Try the next compatible key.
                }
            }
        }
        return 0L;
    }

    private static long safeAddMillis(long now, long seconds) {
        try {
            return Math.addExact(now, Math.multiplyExact(seconds, 1000L));
        } catch (ArithmeticException overflow) {
            return now;
        }
    }
}
