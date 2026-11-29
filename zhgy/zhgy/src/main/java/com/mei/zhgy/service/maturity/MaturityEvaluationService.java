package com.mei.zhgy.service.maturity;

import com.mei.zhgy.service.field.FieldAccessException;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs camera/field maturity evaluation in the background and exposes the
 * progress to the sidebar without making the HTTP request wait for all cameras.
 */
@Service
public class MaturityEvaluationService {
    private static final long COMPLETED_TTL_MS = TimeUnit.MINUTES.toMillis(30);
    private static final long RUNNING_TTL_MS = TimeUnit.HOURS.toMillis(2);

    private final FarmMaturityService maturity;
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final ExecutorService executor;

    public MaturityEvaluationService(FarmMaturityService maturity) {
        this.maturity = maturity;
        AtomicInteger sequence = new AtomicInteger();
        this.executor = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "maturity-evaluation-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    public Map<String, Object> start(Integer farmId, Long actorId, String requestedScope,
                                     List<String> cameraIds, String fieldId) {
        cleanup();
        String scope = requestedScope == null || requestedScope.isBlank()
                ? "FIELD" : requestedScope.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("CAMERA", "FIELD", "FARM").contains(scope)) {
            throw new FieldAccessException(422, "INVALID_SCOPE", "scope must be CAMERA, FIELD or FARM");
        }
        if ("CAMERA".equals(scope) && (cameraIds == null || cameraIds.isEmpty())) {
            throw new FieldAccessException(422, "CAMERA_REQUIRED", "select at least one camera");
        }
        if ("FIELD".equals(scope) && (fieldId == null || fieldId.isBlank())) {
            throw new FieldAccessException(422, "FIELD_REQUIRED", "fieldId is required for FIELD scope");
        }

        String jobId = UUID.randomUUID().toString();
        Job job = new Job(jobId, farmId, actorId);
        jobs.put(jobId, job);
        List<String> selectedCameras = cameraIds == null ? List.of() : List.copyOf(cameraIds);
        String selectedField = "FIELD".equals(scope) ? fieldId : null;

        executor.submit(() -> {
            try {
                Map<String, Object> report = maturity.analyze(farmId, actorId, selectedCameras, selectedField,
                        List.of(), "MATURITY", scope, job::progress);
                job.complete(report);
            } catch (FieldAccessException error) {
                job.fail(error.getCode() + ": " + error.getMessage());
            } catch (Throwable error) {
                job.fail("成熟度评估失败");
            }
        });
        return Map.of("jobId", jobId, "status", "RUNNING");
    }

    public Map<String, Object> get(String jobId, Long actorId) {
        cleanup();
        Job job = jobs.get(jobId);
        if (job == null || !job.actorId.equals(actorId)) {
            throw new FieldAccessException(404, "JOB_NOT_FOUND", "maturity evaluation job not found");
        }
        return job.toMap();
    }

    private void cleanup() {
        long now = System.currentTimeMillis();
        jobs.entrySet().removeIf(entry -> {
            Job job = entry.getValue();
            long age = now - job.updatedAt;
            return "RUNNING".equals(job.status) ? age > RUNNING_TTL_MS : age > COMPLETED_TTL_MS;
        });
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    private static final class Job {
        private final String jobId;
        private final Integer farmId;
        private final Long actorId;
        private final long createdAt = System.currentTimeMillis();
        private volatile String status = "RUNNING";
        private volatile FarmMaturityService.ScanProgress progress =
                new FarmMaturityService.ScanProgress(0, 0, 0, 0);
        private volatile Map<String, Object> report;
        private volatile String error;
        private volatile long updatedAt = createdAt;

        private Job(String jobId, Integer farmId, Long actorId) {
            this.jobId = jobId;
            this.farmId = farmId;
            this.actorId = actorId;
        }

        private synchronized void progress(FarmMaturityService.ScanProgress next) {
            if (next != null) this.progress = next;
            this.updatedAt = System.currentTimeMillis();
        }

        private synchronized void complete(Map<String, Object> report) {
            this.report = report;
            this.status = "COMPLETED";
            this.updatedAt = System.currentTimeMillis();
        }

        private synchronized void fail(String error) {
            this.error = error;
            this.status = "FAILED";
            this.updatedAt = System.currentTimeMillis();
        }

        private synchronized Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("jobId", jobId);
            result.put("farmId", farmId);
            result.put("status", status);
            result.put("createdAt", Instant.ofEpochMilli(createdAt).toString());
            result.put("updatedAt", Instant.ofEpochMilli(updatedAt).toString());
            FarmMaturityService.ScanProgress current = progress;
            Map<String, Object> counts = new LinkedHashMap<>();
            counts.put("total", current.total());
            counts.put("processed", current.processed());
            counts.put("captured", current.captured());
            counts.put("valid", current.valid());
            counts.put("samples", current.samples());
            result.put("progress", counts);
            if (report != null) result.put("report", report);
            if (error != null) result.put("error", error);
            return result;
        }
    }
}
