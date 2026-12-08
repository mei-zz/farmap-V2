package com.mei.zhgy.service.copilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Bounded Tavily Web Search adapter exposed to the Agricultural Agent as an optional tool.
 *
 * <p>The Agent autonomously decides whether a turn needs external/real-time public web information
 * (e.g., latest pesticide policies, market prices, recent pest alerts, or topics outside local
 * orchard records) instead of forcing web search on every turn.</p>
 */
@Service
public class TavilyWebSearchService {
    private static final Logger log = LoggerFactory.getLogger(TavilyWebSearchService.class);
    private static final String DEFAULT_BASE_URL = "https://api.tavily.com/search";
    private static final int MAX_QUERY_LEN = 400;
    private static final int MAX_ANSWER_LEN = 900;
    private static final int MAX_SNIPPET_LEN = 480;
    private static final int MAX_TITLE_LEN = 160;

    private final ObjectMapper mapper = new ObjectMapper();

    @Value("${farmap.ai.tavily.enabled:true}")
    private boolean enabled = true;

    @Value("${farmap.ai.tavily.api-key:}")
    private String apiKey = "";

    @Value("${farmap.ai.tavily.base-url:" + DEFAULT_BASE_URL + "}")
    private String baseUrl = DEFAULT_BASE_URL;

    @Value("${farmap.ai.tavily.proxy-url:}")
    private String proxyUrl = "";

    @Value("${farmap.ai.tavily.connect-timeout-ms:5000}")
    private int connectTimeoutMs = 5000;

    @Value("${farmap.ai.tavily.read-timeout-ms:12000}")
    private int readTimeoutMs = 12000;

    @Value("${farmap.ai.tavily.max-results:5}")
    private int defaultMaxResults = 5;

    private volatile HttpClient cachedClient;

    public TavilyWebSearchService() {}

    /** Package-private constructor for unit/integration tests. */
    TavilyWebSearchService(boolean enabled, String apiKey, String baseUrl, int connectTimeoutMs, int readTimeoutMs, int defaultMaxResults) {
        this.enabled = enabled;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.baseUrl = (baseUrl == null || baseUrl.isBlank()) ? DEFAULT_BASE_URL : baseUrl.trim();
        this.connectTimeoutMs = Math.max(1000, connectTimeoutMs);
        this.readTimeoutMs = Math.max(2000, readTimeoutMs);
        this.defaultMaxResults = Math.max(1, Math.min(6, defaultMaxResults));
    }

    public boolean isConfigured() {
        return enabled && apiKey != null && !apiKey.isBlank();
    }

    public Map<String, Object> search(String rawQuery, String rawTopic, Integer rawMaxResults, Integer rawDays) {
        String query = sanitizeText(rawQuery, MAX_QUERY_LEN);
        if (query.isEmpty()) {
            return unavailable(query, "EMPTY_QUERY", "搜索关键词不能为空");
        }
        if (!isConfigured()) {
            return unavailable(query, "TAVILY_NOT_CONFIGURED", "联网搜索未配置或已禁用");
        }

        String topic = "news".equalsIgnoreCase(rawTopic == null ? "" : rawTopic.trim()) ? "news" : "general";
        int limit = rawMaxResults == null ? Math.min(defaultMaxResults, 5) : Math.max(1, Math.min(6, rawMaxResults));
        Integer days = ("news".equals(topic) && rawDays != null) ? Math.max(1, Math.min(365, rawDays)) : null;

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("api_key", apiKey.trim());
        payload.put("query", query);
        payload.put("topic", topic);
        payload.put("search_depth", "basic");
        payload.put("max_results", limit);
        payload.put("include_answer", true);
        payload.put("include_raw_content", false);
        if (days != null) {
            payload.put("days", days);
        }

        long started = System.currentTimeMillis();
        try {
            String requestBody = mapper.writeValueAsString(payload);
            String endpoint = (baseUrl == null || baseUrl.isBlank()) ? DEFAULT_BASE_URL : baseUrl.trim();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofMillis(Math.max(2000, readTimeoutMs)))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + apiKey.trim())
                    .header("User-Agent", "FarMap-Agronomy-Agent/2.0")
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = sendWithRetry(request, query);
            long elapsedMs = System.currentTimeMillis() - started;
            int statusCode = response.statusCode();
            if (statusCode < 200 || statusCode >= 300) {
                log.warn("Tavily web search HTTP {} for query='{}' ({}ms)", statusCode, query, elapsedMs);
                return unavailable(query, "TAVILY_HTTP_" + statusCode, "联网搜索上游暂不可用（HTTP " + statusCode + "）");
            }

            JsonNode root = mapper.readTree(response.body() == null ? "{}" : response.body());
            String answer = sanitizeText(root.path("answer").asText(""), MAX_ANSWER_LEN);
            List<Map<String, Object>> items = new ArrayList<>();
            JsonNode resultsNode = root.path("results");
            if (resultsNode.isArray()) {
                for (JsonNode node : resultsNode) {
                    if (items.size() >= limit) break;
                    String url = safeHttpUrl(node.path("url").asText(""));
                    if (url.isEmpty()) continue;
                    String title = sanitizeText(node.path("title").asText(""), MAX_TITLE_LEN);
                    String snippet = sanitizeText(node.path("content").asText(""), MAX_SNIPPET_LEN);
                    if (title.isEmpty() && snippet.isEmpty()) continue;
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("title", title.isEmpty() ? extractDomain(url) : title);
                    item.put("url", url);
                    item.put("domain", extractDomain(url));
                    item.put("snippet", snippet);
                    if (node.path("score").isNumber()) {
                        item.put("score", Math.round(node.path("score").asDouble() * 1000.0) / 1000.0);
                    }
                    String published = sanitizeText(node.path("published_date").asText(""), 40);
                    if (!published.isEmpty()) {
                        item.put("publishedDate", published);
                    }
                    items.add(item);
                }
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", (items.isEmpty() && answer.isEmpty()) ? "EMPTY" : "READY");
            result.put("provider", "tavily");
            result.put("query", query);
            result.put("topic", topic);
            if (!answer.isEmpty()) {
                result.put("answer", answer);
            }
            result.put("count", items.size());
            result.put("results", items);
            result.put("elapsedMs", elapsedMs);
            result.put("safetyNote", "外部网页检索结果仅供公开信息参考，涉及施药处方、混配禁忌与采前安全间隔期须严格遵守农业合规红线与农药登记标签。");
            log.info("Tavily web search completed: query='{}', topic={}, hits={}, elapsed={}ms", query, topic, items.size(), elapsedMs);
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Tavily web search interrupted for query='{}'", query);
            return unavailable(query, "TAVILY_INTERRUPTED", "联网搜索被中断");
        } catch (Exception e) {
            log.warn("Tavily web search failed for query='{}': {}", query, e.getClass().getSimpleName());
            return unavailable(query, "TAVILY_REQUEST_FAILED", "联网搜索请求失败，请基于已有农艺知识回答并说明无法联网核验");
        }
    }

    private HttpResponse<String> sendWithRetry(HttpRequest request, String query) throws Exception {
        Exception lastError = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                return httpClient().send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                lastError = e;
                if (attempt < 2) {
                    log.debug("Tavily web search attempt {} failed for query='{}' ({}), retrying once...",
                            attempt, query, e.getClass().getSimpleName());
                    Thread.sleep(250);
                }
            }
        }
        throw lastError;
    }

    private HttpClient httpClient() {
        HttpClient client = cachedClient;
        if (client == null) {
            synchronized (this) {
                client = cachedClient;
                if (client == null) {
                    HttpClient.Builder builder = HttpClient.newBuilder()
                            .version(HttpClient.Version.HTTP_1_1)
                            .connectTimeout(Duration.ofMillis(Math.max(1000, connectTimeoutMs)))
                            .followRedirects(HttpClient.Redirect.NORMAL);
                    InetSocketAddress proxyAddr = resolveProxyAddress(proxyUrl);
                    if (proxyAddr != null) {
                        builder.proxy(ProxySelector.of(proxyAddr));
                        log.info("Tavily web search client configured with HTTP/1.1 proxy {}:{}", proxyAddr.getHostString(), proxyAddr.getPort());
                    }
                    client = builder.build();
                    cachedClient = client;
                }
            }
        }
        return client;
    }

    private static InetSocketAddress resolveProxyAddress(String rawProxy) {
        if (rawProxy == null || rawProxy.isBlank()) return null;
        String candidate = rawProxy.trim();
        if (candidate.contains("=")) {
            for (String part : candidate.split(";")) {
                String p = part.trim();
                if (p.toLowerCase(Locale.ROOT).startsWith("https=")) {
                    candidate = p.substring(6).trim();
                    break;
                }
                if (p.toLowerCase(Locale.ROOT).startsWith("http=")) {
                    candidate = p.substring(5).trim();
                }
            }
        }
        if (!candidate.contains("://")) {
            candidate = "http://" + candidate;
        }
        try {
            URI uri = URI.create(candidate);
            if (uri.getHost() != null && !uri.getHost().isBlank() && uri.getPort() > 0) {
                return new InetSocketAddress(uri.getHost(), uri.getPort());
            }
        } catch (Exception ignored) {
            // Fall back to direct connection if proxy URL is malformed
        }
        return null;
    }

    private static Map<String, Object> unavailable(String query, String reasonCode, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "UNAVAILABLE");
        body.put("provider", "tavily");
        body.put("query", query);
        body.put("reasonCode", reasonCode);
        body.put("message", message);
        body.put("results", List.of());
        body.put("count", 0);
        return body;
    }

    private static String safeHttpUrl(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) return "";
        return trimmed.length() > 500 ? trimmed.substring(0, 500) : trimmed;
    }

    private static String extractDomain(String url) {
        try {
            String host = URI.create(url).getHost();
            if (host == null || host.isBlank()) return "公开网页";
            return host.startsWith("www.") ? host.substring(4) : host;
        } catch (Exception ignored) {
            return "公开网页";
        }
    }

    private static String sanitizeText(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) return "";
        String cleaned = raw.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        return cleaned.length() > maxLen ? cleaned.substring(0, maxLen) + "…" : cleaned;
    }
}
