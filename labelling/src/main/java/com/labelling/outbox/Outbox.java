package com.labelling.outbox;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Writes an event in the caller's transaction (it must have one): the event exists if and only
 * if the change it describes committed. The {@link OutboxRelay} publishes it afterwards.
 */
@Component
public class Outbox {

    public record Event(long id, UUID eventId, String eventType, String aggregateType, UUID aggregateId, String payload,
                        OffsetDateTime createdAt) {}

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Clock clock;

    public Outbox(JdbcClient jdbc, JsonMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID write(String eventType, String aggregateType, UUID aggregateId, JsonNode payload) {
        UUID eventId = UUID.randomUUID();
        jdbc.sql("""
                        insert into outbox_events (event_id, event_type, aggregate_type, aggregate_id, payload, created_at)
                        values (?, ?, ?, ?, cast(? as jsonb), ?)""")
                .params(eventId, eventType, aggregateType, aggregateId, json.writeValueAsString(payload),
                        Timestamp.from(clock.instant()))
                .update();
        return eventId;
    }
}
