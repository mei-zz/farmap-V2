package com.mei.zhgy.controller;

import com.mei.zhgy.context.BaseContext;
import com.mei.zhgy.result.Result;
import com.mei.zhgy.service.field.FieldAccessException;
import com.mei.zhgy.service.maturity.FarmMaturityService;
import com.mei.zhgy.service.maturity.CameraBindingService;
import com.mei.zhgy.service.maturity.MaturityEvaluationService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
public class MaturityAnalysisController {
    private final FarmMaturityService service;
    private final CameraBindingService bindings;
    private final MaturityEvaluationService evaluations;

    public MaturityAnalysisController(FarmMaturityService service, CameraBindingService bindings,
                                      MaturityEvaluationService evaluations) {
        this.service = service;
        this.bindings = bindings;
        this.evaluations = evaluations;
    }

    private Long actor() {
        Long id = BaseContext.getCurrentId();
        if (id == null) throw new FieldAccessException(401, "UNAUTHENTICATED", "authentication required");
        return id;
    }

    @GetMapping("/api/maturity/farms/{farmId}/runs")
    public Result<List<Map<String,Object>>> runs(@PathVariable Integer farmId) {
        return Result.success(service.runs(farmId, actor()));
    }

    @GetMapping("/api/maturity/farms/{farmId}/latest")
    public Result<Map<String,Object>> latest(@PathVariable Integer farmId) {
        return Result.success(service.latest(farmId, actor()));
    }

    @GetMapping("/api/maturity/runs/{runId}")
    public Result<Map<String,Object>> run(@PathVariable String runId) {
        return Result.success(service.run(runId, actor()));
    }

    /**
     * Starts a camera- or field-scoped maturity evaluation. The response is a
     * job id; poll /api/maturity/jobs/{jobId} for capture/inference progress.
     */
    @PostMapping("/api/maturity/farms/{farmId}/evaluate")
    public Result<Map<String,Object>> evaluate(@PathVariable Integer farmId,
                                               @RequestBody(required = false) EvaluateRequest body) {
        EvaluateRequest request = body == null ? new EvaluateRequest(null, List.of(), null) : body;
        return Result.success(evaluations.start(farmId, actor(), request.scope(),
                request.cameraIds(), request.fieldId()));
    }

    @GetMapping("/api/maturity/jobs/{jobId}")
    public Result<Map<String,Object>> job(@PathVariable String jobId) {
        return Result.success(evaluations.get(jobId, actor()));
    }

    public record EvaluateRequest(String scope, List<String> cameraIds, String fieldId) {}

    public record BindingRequest(String cameraId, String fieldId, String areaId, String areaName) {}

    @GetMapping("/api/farms/{farmId}/camera-bindings")
    public Result<List<Map<String,Object>>> bindings(@PathVariable Integer farmId) {
        return Result.success(bindings.list(farmId, actor()));
    }

    @PutMapping("/api/farms/{farmId}/camera-bindings")
    public Result<Map<String,Object>> bind(@PathVariable Integer farmId, @RequestBody BindingRequest body) {
        return Result.success(bindings.bind(farmId, actor(), body.cameraId(), body.fieldId(), body.areaId(), body.areaName()));
    }

    @ExceptionHandler(FieldAccessException.class)
    public ResponseEntity<Result<Object>> handle(FieldAccessException e) {
        return ResponseEntity.status(e.getHttpStatus()).body(Result.error(e.getCode() + ": " + e.getMessage()));
    }
}
