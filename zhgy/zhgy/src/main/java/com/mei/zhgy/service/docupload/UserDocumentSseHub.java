package com.mei.zhgy.service.docupload;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import javax.annotation.PreDestroy;
import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Per-user SSE hub for real-time user document upload & async processing events
 * (FAST_READY, OCR_PROGRESS, DEEP_PROGRESS, MEDIA_AND_KG_READY, OVERLAY_INDEXED,
 * DOWNGRADED, DELETING, DELETED, FAILED) with 10-second keepalive heartbeat.
 */
@Component
public class UserDocumentSseHub {
    private static final Logger log = LoggerFactory.getLogger(UserDocumentSseHub.class);
    private static final long SSE_TIMEOUT_MS = 30 * 60 * 1000L;

    private final ConcurrentHashMap<Long, Set<SseEmitter>> emittersByUser = new ConcurrentHashMap<>();
    private final ScheduledExecutorService heartbeatPool = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "farmap-doc-sse-heartbeat");
        t.setDaemon(true);
        return t;
    });

    public UserDocumentSseHub() {
        heartbeatPool.scheduleAtFixedRate(this::sendHeartbeats, 10, 10, TimeUnit.SECONDS);
    }

    public SseEmitter subscribe(Long userId) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        Set<SseEmitter> set = emittersByUser.computeIfAbsent(userId, k -> new CopyOnWriteArraySet<>());
        set.add(emitter);
        Runnable cleanup = () -> {
            set.remove(emitter);
            if (set.isEmpty()) emittersByUser.remove(userId, set);
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> { cleanup.run(); emitter.complete(); });
        emitter.onError(e -> cleanup.run());
        try {
            emitter.send(SseEmitter.event()
                    .name("connected")
                    .data(Map.of("status", "CONNECTED", "at", Instant.now().toString())));
        } catch (IOException ex) {
            cleanup.run();
        }
        return emitter;
    }

    public void publish(Long userId, String eventName, Map<String, Object> payload) {
        if (userId == null) return;
        Set<SseEmitter> set = emittersByUser.get(userId);
        if (set == null || set.isEmpty()) return;
        Map<String, Object> enriched = new LinkedHashMap<>(payload == null ? Map.of() : payload);
        enriched.putIfAbsent("event", eventName);
        enriched.putIfAbsent("at", Instant.now().toString());
        for (SseEmitter emitter : set) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(enriched));
            } catch (Exception ex) {
                set.remove(emitter);
            }
        }
    }

    private void sendHeartbeats() {
        String now = Instant.now().toString();
        for (Map.Entry<Long, Set<SseEmitter>> entry : emittersByUser.entrySet()) {
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().name("heartbeat").data(Map.of("ts", now)));
                } catch (Exception ex) {
                    entry.getValue().remove(emitter);
                }
            }
            if (entry.getValue().isEmpty()) {
                emittersByUser.remove(entry.getKey(), entry.getValue());
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        heartbeatPool.shutdownNow();
        for (Set<SseEmitter> set : emittersByUser.values()) {
            for (SseEmitter e : set) {
                try { e.complete(); } catch (Exception ignored) { }
            }
        }
        emittersByUser.clear();
        log.debug("UserDocumentSseHub shut down");
    }
}
