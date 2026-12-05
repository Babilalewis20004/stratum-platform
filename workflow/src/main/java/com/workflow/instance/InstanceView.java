package com.workflow.instance;

import java.time.OffsetDateTime;
import java.util.UUID;

/** A workflow instance with what started it. */
public record InstanceView(UUID id, String definitionName, int definitionVersion, String status, String currentStep,
                           UUID eventId, String eventType, UUID aggregateId, OffsetDateTime createdAt,
                           OffsetDateTime updatedAt) {}
