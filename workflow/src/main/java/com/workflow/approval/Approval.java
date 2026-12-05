package com.workflow.approval;

import java.time.OffsetDateTime;
import java.util.UUID;

public record Approval(UUID id, UUID instanceId, String stepId, String assignee, String status, OffsetDateTime dueAt,
                       String decidedBy, String comment, OffsetDateTime createdAt, OffsetDateTime decidedAt) {}
