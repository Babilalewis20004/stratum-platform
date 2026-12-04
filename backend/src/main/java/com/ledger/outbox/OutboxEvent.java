package com.ledger.outbox;

import java.time.OffsetDateTime;
import java.util.UUID;

/** An outbox row as handed to a publisher. {@code payload} is the raw JSON document. */
public record OutboxEvent(long id, UUID eventId, String aggregateType, UUID aggregateId, String eventType,
                          String payload, OffsetDateTime createdAt) {
}
