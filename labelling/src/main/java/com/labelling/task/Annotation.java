package com.labelling.task;

import java.time.OffsetDateTime;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

public record Annotation(UUID id, UUID itemId, UUID labellerId, JsonNode payload, OffsetDateTime createdAt) {}
