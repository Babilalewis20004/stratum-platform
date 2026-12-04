package com.ledger.outbox;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Appends a domain event to the outbox. MANDATORY propagation: an event may only be written
 * inside the transaction that makes the state change it describes, so both commit or neither.
 */
@Component
public class OutboxWriter {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public OutboxWriter(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID append(String aggregateType, UUID aggregateId, String eventType, Object payload) {
        UUID eventId = UUID.randomUUID();
        jdbc.sql("""
                        insert into outbox_events (event_id, aggregate_type, aggregate_id, event_type, payload)
                        values (?, ?, ?, ?, cast(? as jsonb))""")
                .params(eventId, aggregateType, aggregateId, eventType, json.writeValueAsString(payload))
                .update();
        return eventId;
    }
}
