package com.workflow.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The engine's meters, scraped from {@code /actuator/prometheus} on the management port.
 *
 * <p>Counts that describe database changes are recorded {@link #afterCommit after the commit},
 * so a step whose checkpoint rolled back (a crash, a lost lease) is never counted.
 *
 * <p>Tenant and definition names are labels. That suits tenants in the hundreds; with many
 * thousands, per-tenant series would move to logs or a sampled subset.
 */
@Component
public class WorkflowMetrics {

    private final MeterRegistry registry;

    public WorkflowMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** Runs {@code r} once the current transaction commits (at once if there is none). */
    public static void afterCommit(Runnable r) {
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

    // --- events ---------------------------------------------------------------------------

    /** A ledger event taken in (or recognised as a redelivery), and how long after the ledger committed it. */
    public void event(boolean duplicate, Duration lag) {
        String result = duplicate ? "duplicate" : "accepted";
        Counter.builder("workflow.events").description("Ledger events consumed").tag("result", result)
                .register(registry).increment();
        if (!duplicate) {
            Timer.builder("workflow.event.lag").description("From the ledger's commit to the engine taking the event in")
                    .publishPercentileHistogram().minimumExpectedValue(Duration.ofMillis(5))
                    .maximumExpectedValue(Duration.ofMinutes(5)).register(registry).record(nonNegative(lag));
        }
    }

    public void started(String tenant, String definition) {
        Counter.builder("workflow.instances.started").tag("tenant", tenant).tag("definition", definition)
                .register(registry).increment();
    }

    public void deadLetter(String action) {
        Counter.builder("workflow.dead_letters").description("Records parked on, or replayed from, the dead-letter topic")
                .tag("action", action).register(registry).increment();
    }

    // --- the engine -----------------------------------------------------------------------

    public void claimed(int count, Duration took) {
        Timer.builder("workflow.claim").description("One claim transaction (lock tenants, deal, lease)")
                .publishPercentileHistogram().minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofSeconds(5)).register(registry).record(took);
        if (count > 0) {
            Counter.builder("workflow.instances.claimed").register(registry).increment(count);
        }
    }

    /** From an instance coming due (started, woken, retry time reached) to a worker claiming it. */
    public void claimDelay(Duration waited) {
        Timer.builder("workflow.claim.delay").description("From an instance coming due to a worker claiming it")
                .publishPercentileHistogram().minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofHours(1)).register(registry).record(nonNegative(waited));
    }

    public void recovered() {
        Counter.builder("workflow.leases.recovered").description("Instances taken over after their worker's lease expired")
                .register(registry).increment();
    }

    /** One step run: its type, what it decided, and how long it took (a ledger call, mostly). */
    public void step(String type, String outcome, Duration took) {
        Timer.builder("workflow.steps").tag("type", type).tag("outcome", outcome)
                .publishPercentileHistogram().minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofSeconds(30)).register(registry).record(took);
    }

    public void retry(String phase) {
        Counter.builder("workflow.retries").tag("phase", phase).register(registry).increment();
    }

    public void compensation(String result) {
        Counter.builder("workflow.compensations").description("Completed steps undone, or left for an operator")
                .tag("result", result).register(registry).increment();
    }

    /**
     * An instance reached a final status. {@code sinceEvent}: from the ledger committing the
     * triggering transaction to now, the latency a customer of the workflow sees.
     */
    public void ended(String tenant, String definition, String status, Duration sinceEvent) {
        Counter.builder("workflow.instances.finished").tag("tenant", tenant).tag("definition", definition)
                .tag("status", status).register(registry).increment();
        Timer.builder("workflow.instance.e2e").description("From the ledger event to the instance finishing")
                .tag("tenant", tenant).tag("status", status)
                .publishPercentileHistogram().minimumExpectedValue(Duration.ofMillis(10))
                .maximumExpectedValue(Duration.ofHours(1)).register(registry).record(nonNegative(sinceEvent));
    }

    // --- the ledger -----------------------------------------------------------------------

    public void ledgerCall(String operation, String result, Duration took) {
        Timer.builder("workflow.ledger.calls").tag("operation", operation).tag("result", result)
                .publishPercentileHistogram().minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofSeconds(15)).register(registry).record(took);
    }

    private static Duration nonNegative(Duration d) {
        return d.isNegative() ? Duration.ZERO : d;
    }
}
