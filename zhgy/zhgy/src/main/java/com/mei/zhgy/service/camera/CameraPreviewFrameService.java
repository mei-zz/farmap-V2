package com.mei.zhgy.service.camera;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Captures one server-side frame from a live Hikvision preview page. The
 * preview URL, which can embed a short-lived token, is sent only over the
 * worker's stdin pipe; it is never placed in argv, environment variables or logs.
 */
@Service
@Slf4j
public class CameraPreviewFrameService {
    private static final int JPEG_SOI = 0xFFD8;
    private static final int JPEG_EOI = 0xFFD9;
    private static final int MAX_PREVIEW_URL_LENGTH = 8192;
    private static final int MAX_DIAGNOSTIC_LINE = 160;
    private static final Set<String> ENV_ALLOWLIST = Set.of(
            "PATH", "Path", "SystemRoot", "SYSTEMROOT", "WINDIR", "HOME", "USERPROFILE",
            "TMP", "TEMP", "LANG", "LC_ALL", "TZ", "LOCALAPPDATA", "APPDATA",
            "XDG_CACHE_HOME", "XDG_CONFIG_HOME", "PLAYWRIGHT_BROWSERS_PATH",
            "FARMAP_CAMERA_PREVIEW_CHROMIUM", "PLAYWRIGHT_CHROMIUM_EXECUTABLE_PATH", "CHROME_PATH",
            "ProgramFiles", "ProgramFiles(x86)", "NODE_EXTRA_CA_CERTS",
            "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY", "http_proxy", "https_proxy", "no_proxy");
    private static final Set<String> VENDOR_DOMAINS = Set.of("ys7.com", "hikyun.com", "hik-cloud.com");

    private final HikCameraPreviewService previews;
    private final Semaphore slots;
    private final String node;
    private final String worker;
    private final long acquireTimeoutMs;
    private final long processTimeoutMs;
    private final long readyTimeoutMs;
    private final int maxFrameBytes;

    public CameraPreviewFrameService(
            HikCameraPreviewService previews,
            @Value("${farmap.camera.preview.node:node}") String node,
            @Value("${farmap.camera.preview.worker:pi-runtime/capture-preview.mjs}") String worker,
            @Value("${farmap.camera.preview.max-concurrency:4}") int maxConcurrency,
            @Value("${farmap.camera.preview.acquire-timeout-ms:20000}") long acquireTimeoutMs,
            @Value("${farmap.camera.preview.timeout-ms:65000}") long processTimeoutMs,
            @Value("${farmap.camera.preview.ready-timeout-ms:24000}") long readyTimeoutMs,
            @Value("${farmap.camera.preview.max-frame-bytes:6291456}") int maxFrameBytes) {
        this.previews = previews;
        this.node = node == null || node.isBlank() ? "node" : node;
        this.worker = worker == null || worker.isBlank() ? "pi-runtime/capture-preview.mjs" : worker;
        this.slots = new Semaphore(Math.max(1, Math.min(4, maxConcurrency)), true);
        this.acquireTimeoutMs = Math.max(250, acquireTimeoutMs);
        this.processTimeoutMs = Math.max(5_000, Math.min(120_000, processTimeoutMs));
        this.readyTimeoutMs = Math.max(3_000, Math.min(60_000, readyTimeoutMs));
        this.maxFrameBytes = Math.max(65_536, Math.min(20 * 1024 * 1024, maxFrameBytes));
    }

    /** Captures a JPEG from an already-authorized camera. No user or farm lookup is repeated here. */
    public byte[] capture(FarmCamera camera) {
        if (camera == null) throw new IllegalArgumentException("摄像头信息不能为空");
        String serial = camera.serial();
        if (serial == null || serial.isBlank()) throw new IllegalArgumentException("摄像头序列号不能为空");

        boolean acquired;
        try {
            acquired = slots.tryAcquire(acquireTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("监控画面抓取已取消");
        }
        if (!acquired) throw new IllegalStateException("监控画面抓取繁忙，请稍后重试");

        try {
            Map<String, Object> tokenResponse = previews.token();
            Object tokenValue = tokenResponse == null ? null : tokenResponse.get("accessToken");
            String accessToken = tokenValue == null ? "" : String.valueOf(tokenValue);
            if (accessToken.isBlank()) throw new IllegalStateException("获取海康访问令牌失败");

            JsonNode envelope = previews.preview(accessToken, serial.trim());
            String previewUrl = findPreviewUrl(envelope);
            if (previewUrl == null) throw new IllegalStateException("该摄像头暂时无法获取预览地址");
            return renderPreview(previewUrl);
        } finally {
            slots.release();
        }
    }

    private byte[] renderPreview(String previewUrl) {
        Path workerPath = resolveWorker();
        ProcessBuilder builder = new ProcessBuilder(node, workerPath.toString());
        Map<String, String> inherited = new HashMap<>(builder.environment());
        builder.environment().clear();
        for (String name : ENV_ALLOWLIST) {
            String value = inherited.get(name);
            if (value != null) builder.environment().put(name, value);
        }
        builder.environment().put("FARMAP_CAMERA_PREVIEW_READY_MS", String.valueOf(readyTimeoutMs));

        Process process = null;
        Thread stdoutReader = null;
        Thread stderrReader = null;
        ByteArrayOutputStream stdout = new ByteArrayOutputStream(65_536);
        AtomicReference<String> readFailure = new AtomicReference<>();
        AtomicReference<String> diagnostic = new AtomicReference<>();
        try {
            process = builder.start();
            Process running = process;
            stdoutReader = daemon(() -> readStdout(running, stdout, maxFrameBytes, readFailure), "camera-preview-stdout");
            stderrReader = daemon(() -> readStderr(running, diagnostic), "camera-preview-stderr");
            stdoutReader.start();
            stderrReader.start();

            try (OutputStream input = process.getOutputStream()) {
                input.write(previewUrl.getBytes(StandardCharsets.UTF_8));
                input.write('\n');
                input.flush();
            } catch (IOException ignored) {
                // A fast worker failure is reported through the exit code and safe stderr diagnostic.
            }

            if (!process.waitFor(processTimeoutMs, TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("监控画面渲染超时");
            }
            stdoutReader.join(2_000);
            stderrReader.join(1_000);

            if (readFailure.get() != null) {
                throw new IllegalStateException("未能从实时预览取得可用画面");
            }
            if (stdoutReader.isAlive()) throw new IllegalStateException("未能从实时预览取得可用画面");

            int exitCode = process.exitValue();
            if (exitCode != 0) {
                String code = diagnostic.get();
                throw new IllegalStateException(code == null
                        ? "未能从实时预览取得可用画面"
                        : "未能从实时预览取得可用画面（" + code + "）");
            }

            byte[] frame = stdout.toByteArray();
            if (!isJpeg(frame)) throw new IllegalStateException("实时预览未返回有效画面");
            return frame;
        } catch (IOException failure) {
            throw new IllegalStateException("监控画面渲染组件不可用");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("监控画面渲染已取消");
        } finally {
            terminateTree(process);
            closeQuietly(process == null ? null : process.getInputStream());
            closeQuietly(process == null ? null : process.getErrorStream());
            closeQuietly(process == null ? null : process.getOutputStream());
            joinQuietly(stdoutReader);
            joinQuietly(stderrReader);
        }
    }

    private Path resolveWorker() {
        Path configured;
        try {
            configured = Paths.get(worker);
        } catch (RuntimeException invalidPath) {
            throw new IllegalStateException("监控预览渲染组件未安装");
        }
        if (configured.isAbsolute()) {
            Path normalized = configured.normalize();
            if (Files.isRegularFile(normalized)) return normalized;
            throw new IllegalStateException("监控预览渲染组件未安装");
        }

        Path current = Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        Path cursor = current;
        for (int depth = 0; depth < 6 && cursor != null; depth++, cursor = cursor.getParent()) {
            Path direct = cursor.resolve(configured).normalize();
            if (Files.isRegularFile(direct)) return direct;
            Path backendLayout = cursor.resolve("zhgy").resolve("zhgy").resolve(configured).normalize();
            if (Files.isRegularFile(backendLayout)) return backendLayout;
        }
        throw new IllegalStateException("监控预览渲染组件未安装");
    }

    private static void readStdout(Process process, ByteArrayOutputStream output, int maxBytes,
                                   AtomicReference<String> failure) {
        try (InputStream input = process.getInputStream()) {
            byte[] buffer = new byte[16_384];
            int total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    failure.compareAndSet(null, "OUTPUT_TOO_LARGE");
                    process.destroyForcibly();
                    return;
                }
                output.write(buffer, 0, read);
            }
        } catch (IOException ignored) {
            if (process.isAlive()) failure.compareAndSet(null, "OUTPUT_READ_FAILED");
        }
    }

    private static void readStderr(Process process, AtomicReference<String> diagnostic) {
        try (BufferedReader input = new BufferedReader(
                new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = input.readLine()) != null) {
                if (line.length() <= MAX_DIAGNOSTIC_LINE && line.matches("CAMERA_PREVIEW [A-Z0-9_]{1,64}")) {
                    diagnostic.compareAndSet(null, line.substring("CAMERA_PREVIEW ".length()));
                    log.warn("Camera preview worker reported {}", line);
                }
            }
        } catch (IOException ignored) {
            // The exit code is the authoritative failure signal.
        }
    }

    private static String findPreviewUrl(JsonNode envelope) {
        if (envelope == null) return null;
        String address = envelope.path("data").path("previewUrl").asText("").trim();
        if (address.isEmpty() || address.length() > MAX_PREVIEW_URL_LENGTH) return null;
        try {
            URI uri = URI.create(address);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getPort() != -1 && uri.getPort() != 443) return null;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            return VENDOR_DOMAINS.stream().anyMatch(domain -> host.equals(domain) || host.endsWith("." + domain))
                    ? address : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static boolean isJpeg(byte[] bytes) {
        if (bytes == null || bytes.length < 4) return false;
        int first = ((bytes[0] & 0xFF) << 8) | (bytes[1] & 0xFF);
        int lastOffset = bytes.length - 2;
        int last = ((bytes[lastOffset] & 0xFF) << 8) | (bytes[lastOffset + 1] & 0xFF);
        return first == JPEG_SOI && last == JPEG_EOI;
    }

    private static Thread daemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        return thread;
    }

    private static void terminateTree(Process process) {
        if (process == null) return;
        List<ProcessHandle> descendants = new ArrayList<>(process.descendants().toList());
        for (ProcessHandle descendant : descendants) {
            try { descendant.destroy(); } catch (RuntimeException ignored) { }
        }
        process.destroy();
        try { process.waitFor(750, TimeUnit.MILLISECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        for (ProcessHandle descendant : descendants) {
            if (descendant.isAlive()) {
                try { descendant.destroyForcibly(); } catch (RuntimeException ignored) { }
            }
        }
        if (process.isAlive()) process.destroyForcibly();
        try { process.waitFor(1_000, TimeUnit.MILLISECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) return;
        try { closeable.close(); } catch (IOException ignored) { }
    }

    private static void joinQuietly(Thread thread) {
        if (thread == null || thread == Thread.currentThread()) return;
        try { thread.join(500); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
