package com.labelling.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The service's own metrics, on the management port's {@code /actuator/prometheus}. Projects are
 * a tag (operators create a handful, not millions); labellers are not, to keep series bounded.
 *
 * <p>Anything counted inside a transaction is counted once it commits, so a rolled-back
 * submission or a retried one is never counted twice.
 */
@Component
public class LabellingMetrics {

    private final MeterRegistry registry;

    public LabellingMetrics(MeterRegistry registry, JdbcClient jdbc) {
        this.registry = registry;
        // Read on each scrape: cheap, thanks to the partial index on unpublished events.
        Gauge.builder("labelling.outbox.unpublished", jdbc,
                        j -> j.sql("select count(*) from outbox_events where published_at is null").query(Long.class).single())
                .description("Events written but not yet acknowledged by Kafka").register(registry);
        Gauge.builder("labelling.outbox.oldest.age", jdbc,
                        j -> j.sql("select coalesce(extract(epoch from now() - min(created_at)), 0) from outbox_events where published_at is null")
                                .query(Double.class).single())
                .baseUnit("seconds").description("Age of the oldest unpublished event: how far behind the relay is").register(registry);
    }

    /** How long asking for a task took, and what came of it: a task, or nothing left. */
    public void next(String project, boolean found, Duration took) {
        Timer.builder("labelling.tasks.next").tag("project", project).tag("outcome", found ? "task" : "none")
                .description("Handing out a task, lock waits included")
                .publishPercentileHistogram().register(registry).record(took);
    }

    public void leasesExpired(String project, int n) {
        if (n > 0) {
            afterCommit(() -> Counter.builder("labelling.leases.expired").tag("project", project)
                    .description("Leases that ran out and whose slot went to someone else").register(registry).increment(n));
        }
    }

    public void submitted(String project, boolean gold) {
        afterCommit(() -> Counter.builder("labelling.annotations.submitted").tag("project", project).tag("gold", String.valueOf(gold))
                .register(registry).increment());
    }

    /** An item reached what it needed: complete, one more annotation (extended), or disputed. */
    public void settled(String project, String outcome) {
        afterCommit(() -> Counter.builder("labelling.items.settled").tag("project", project).tag("outcome", outcome)
                .register(registry).increment());
    }

    public void paid(String currency, long amount) {
        payout("paid");
        Counter.builder("labelling.payouts.amount").tag("currency", currency).baseUnit("minor_units")
                .description("Money paid to labellers").register(registry).increment(amount);
    }

    public void failed() {
        payout("failed");
    }

    public void unavailable() {
        payout("unavailable");
    }

    public void held() {
        afterCommit(() -> payout("held"));
    }

    private void payout(String outcome) {
        Counter.builder("labelling.payouts").tag("outcome", outcome)
                .description("Payout attempts: paid, refused by the ledger, ledger unavailable, or held for quality")
                .register(registry).increment();
    }

    private static void afterCommit(Runnable r) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    r.run();
                }
            });
        } else {
            r.run();
        }
    }
}
