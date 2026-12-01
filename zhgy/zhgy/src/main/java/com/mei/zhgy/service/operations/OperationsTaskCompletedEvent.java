package com.mei.zhgy.service.operations;

import java.time.Instant;

/**
 * Post-commit domain event published when an Operations task transitions to COMPLETED.
 * Consumed by {@link AgronomyDagGateService} to compute downstream unlock windows and
 * automatically unlock eligible BLOCKED tasks.
 */
public record OperationsTaskCompletedEvent(String taskId, Instant completedAt, Long actorId) {}
