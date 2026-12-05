package com.labelling.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.labelling.IntegrationTest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;

/** The relay never skips an event: it stops at a failure and resumes there, in order. */
class OutboxRelayIntegrationTest extends IntegrationTest {

    @Autowired
    PlatformTransactionManager transactions;

    UUID event(String type) {
        UUID id = UUID.randomUUID();
        jdbc.sql("insert into outbox_events (event_id, event_type, aggregate_type, aggregate_id, payload, created_at) values (?, ?, 'item', ?, '{}', now())")
                .params(id, type, UUID.randomUUID()).update();
        return id;
    }

    boolean published(UUID eventId) {
        return jdbc.sql("select published_at is not null from outbox_events where event_id = ?").param(eventId).query(Boolean.class).single();
    }

    @Test
    void aFailedEventStopsTheBatchAndIsRetriedFirst() {
        UUID first = event("test.first");
        UUID second = event("test.second");

        OutboxRelay broken = new OutboxRelay(appJdbc, e -> {
            if (e.eventId().equals(first)) {
                throw new IllegalStateException("broker down");
            }
        }, transactions);
        broken.relayBatch();
        assertThat(published(first)).isFalse();
        assertThat(published(second)).as("not sent past the failure, so order holds").isFalse();

        List<UUID> sent = new ArrayList<>();
        new OutboxRelay(appJdbc, e -> sent.add(e.eventId()), transactions).relayBatch();
        assertThat(published(first)).isTrue();
        assertThat(published(second)).isTrue();
        assertThat(sent.indexOf(first)).isLessThan(sent.indexOf(second));
    }
}
