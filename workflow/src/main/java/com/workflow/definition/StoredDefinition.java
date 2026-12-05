package com.workflow.definition;

import java.time.OffsetDateTime;
import java.util.UUID;

/** One immutable version of a tenant's workflow definition. */
public record StoredDefinition(UUID id, UUID tenantId, String name, int version, OffsetDateTime createdAt,
                               WorkflowDefinition definition) {}
