package com.workflow.instance;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * A workflow instance with what started it. {@code dueAt}: when it next runs (a timer, a retry,
 * an approval's timeout); {@code attempts} and {@code lastError}: a step that is being retried;
 * {@code cancelRequested}: a cancel waiting for the running step to finish.
 */
public record InstanceView(UUID id, String definitionName, int definitionVersion, String status, String currentStep,
                           UUID eventId, String eventType, UUID aggregateId, OffsetDateTime dueAt, int attempts,
                           String lastError, boolean cancelRequested, OffsetDateTime createdAt, OffsetDateTime updatedAt,
                           OffsetDateTime completedAt) {

    /** One line of an instance's timeline. */
    public record HistoryEntry(long id, String stepId, String kind, String detail, OffsetDateTime at) {}
}
