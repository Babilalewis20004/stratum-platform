package com.labelling.outbox;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes unpublished outbox events in order, marking each published only after the
 * publisher returns (for Kafka: after the broker's acknowledgement). Delivery is therefore at
 * least once: a crash between the acknowledgement and the mark sends the event again, and
 * consumers de-duplicate on {@code eventId} (the workflow engine's inbox does).
 *
 * <p>{@code FOR UPDATE SKIP LOCKED}: several instances can relay without sending a row twice at
 * the same time. A batch stops at the first failure, so a failing event is retried, not skipped.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final int BATCH = 100;

    private final JdbcClient jdbc;
    private final Consumer<Outbox.Event> publisher;
    private final TransactionTemplate tx;

    public OutboxRelay(JdbcClient jdbc, OutboxConfig.Publisher publisher, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.publisher = publisher;
        this.tx = new TransactionTemplate(transactions);
    }

    @Scheduled(fixedDelayString = "${labelling.outbox.poll-interval:1s}")
    public void poll() {
        try {
            relayBatch();
        } catch (RuntimeException e) {
            log.warn("Outbox relay failed; will retry: {}", e.getMessage());
        }
    }

    /** Publishes up to one batch; returns how many were published. */
    public int relayBatch() {
        Integer n = tx.execute(s -> {
            List<Outbox.Event> batch = jdbc.sql("""
                            select id, event_id, event_type, aggregate_type, aggregate_id, payload::text as payload, created_at
                              from outbox_events where published_at is null
                             order by id limit ?
                               for update skip locked""")
                    .param(BATCH)
                    .query((rs, i) -> new Outbox.Event(rs.getLong("id"), rs.getObject("event_id", UUID.class),
                            rs.getString("event_type"), rs.getString("aggregate_type"), rs.getObject("aggregate_id", UUID.class),
                            rs.getString("payload"), rs.getObject("created_at", OffsetDateTime.class)))
                    .list();
            int published = 0;
            for (Outbox.Event e : batch) {
                try {
                    publisher.accept(e);
                } catch (RuntimeException ex) {
                    log.warn("Publishing event {} ({}) failed; will retry: {}", e.eventId(), e.eventType(), ex.getMessage());
                    break;
                }
                jdbc.sql("update outbox_events set published_at = now() where id = ?").param(e.id()).update();
                published++;
            }
            return published;
        });
        return n == null ? 0 : n;
    }
}
