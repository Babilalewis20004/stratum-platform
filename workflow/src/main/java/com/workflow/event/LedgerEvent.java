package com.workflow.event;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.UUID;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The envelope the ledger's outbox relay publishes (see the ledger's KafkaOutboxPublisher):
 * {@code {eventId, eventType, aggregateType, aggregateId, occurredAt, payload}}.
 */
public record LedgerEvent(UUID eventId, String eventType, String aggregateType, UUID aggregateId, Instant occurredAt,
                          JsonNode payload) {

    /** A record that can never be processed, however often it is retried: it goes to the dead-letter topic. */
    public static class MalformedEventException extends RuntimeException {
        public MalformedEventException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static LedgerEvent parse(String value, JsonMapper json) {
        if (value == null) {
            throw new MalformedEventException("record has no value", null);
        }
        try {
            JsonNode n = json.readTree(value);
            JsonNode payload = n.get("payload");
            if (payload == null || !payload.isObject()) {
                throw new MalformedEventException("payload must be a JSON object", null);
            }
            return new LedgerEvent(
                    UUID.fromString(text(n, "eventId")),
                    text(n, "eventType"),
                    text(n, "aggregateType"),
                    UUID.fromString(text(n, "aggregateId")),
                    Instant.parse(text(n, "occurredAt")),
                    payload);
        } catch (JacksonException | IllegalArgumentException | DateTimeParseException e) {
            throw new MalformedEventException("not a ledger event envelope: " + e.getMessage(), e);
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || !v.isString() || v.asString().isBlank()) {
            throw new MalformedEventException(field + " is required", null);
        }
        return v.asString();
    }
}
