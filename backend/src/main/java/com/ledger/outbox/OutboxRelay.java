package com.ledger.outbox;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Polls the outbox and hands unpublished events to the {@link OutboxPublisher} in id order.
 *
 * <p>{@code FOR UPDATE SKIP LOCKED} lets several app instances relay concurrently without
 * publishing the same row twice at the same time. A batch stops at the first failure so a
 * poison event is retried rather than skipped. With one relay instance, per-table order is
 * preserved; with several, consumers must not rely on global ordering.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int BATCH_SIZE = 100;

    private final JdbcClient jdbc;
    private final OutboxPublisher publisher;
    private final TransactionTemplate tx;

    public OutboxRelay(JdbcClient jdbc, OutboxPublisher publisher, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.publisher = publisher;
        this.tx = tx;
    }

    @Scheduled(fixedDelayString = "${ledger.outbox.poll-interval:PT1S}")
    public void poll() {
        relayBatch();
    }

    /**
     * Publishes up to one batch in a single DB transaction (so the SKIP LOCKED row locks are
     * held while publishing); returns how many events were published.
     */
    public int relayBatch() {
        Integer published = tx.execute(status -> relayBatchInTransaction());
        return published == null ? 0 : published;
    }

    private int relayBatchInTransaction() {
        List<OutboxEvent> batch = jdbc.sql("""
                        select id, event_id, aggregate_type, aggregate_id, event_type, payload::text as payload, created_at
                          from outbox_events
                         where published_at is null
                         order by id
                         limit ?
                           for update skip locked""")
                .param(BATCH_SIZE)
                .query((rs, n) -> new OutboxEvent(rs.getLong("id"), rs.getObject("event_id", UUID.class),
                        rs.getString("aggregate_type"), rs.getObject("aggregate_id", UUID.class),
                        rs.getString("event_type"), rs.getString("payload"),
                        rs.getObject("created_at", OffsetDateTime.class)))
                .list();

        int published = 0;
        for (OutboxEvent event : batch) {
            try {
                publisher.publish(event);
            } catch (RuntimeException e) {
                log.warn("Outbox publish failed for event {} ({}); will retry", event.eventId(), event.eventType(), e);
                break;
            }
            jdbc.sql("update outbox_events set published_at = now() where id = ?").param(event.id()).update();
            published++;
        }
        return published;
    }
}
