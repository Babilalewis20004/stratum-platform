package com.workflow.engine;

import static com.workflow.engine.InstanceRuntime.history;
import static com.workflow.engine.InstanceRuntime.truncate;
import static com.workflow.engine.InstanceRuntime.ts;

import com.workflow.engine.InstanceRuntime.Claimed;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

/**
 * Runs workflow instances. Any number of engine nodes can run side by side: they share nothing
 * but the database, claim work with {@code SKIP LOCKED}, and fence each other out with lease
 * tokens (see {@link InstanceRuntime}).
 *
 * <p>An instance runs step after step in one claim until it must wait (a timer, an approval),
 * retry, fail or finish, checkpointing after every step. A crash therefore repeats at most the
 * step that was in progress, and steps are written to be safe to repeat.
 */
@Component
public class Engine implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(Engine.class);

    private final InstanceRuntime runtime;
    private final Steps steps;
    private final EngineProperties props;
    private final Clock clock;
    private final String owner;
    private final ExecutorService pool;
    private final Semaphore slots;

    public Engine(InstanceRuntime runtime, Steps steps, EngineProperties props, Clock clock) {
        this.runtime = runtime;
        this.steps = steps;
        this.props = props;
        this.clock = clock;
        this.owner = hostname() + "/" + UUID.randomUUID().toString().substring(0, 8);
        this.pool = Executors.newFixedThreadPool(props.workers(), Thread.ofPlatform().name("engine-", 0).factory());
        this.slots = new Semaphore(props.workers());
    }

    public String owner() {
        return owner;
    }

    /** One poll (the scheduler calls this): claims as many due instances as there are free workers. */
    public int poll() {
        int free = slots.availablePermits();
        if (free == 0) {
            return 0;
        }
        Instant now = clock.instant();
        List<Claimed> claimed = runtime.claim(now, free, owner, now.plus(props.lease()));
        for (Claimed c : claimed) {
            slots.acquireUninterruptibly();
            pool.execute(() -> {
                try {
                    run(c);
                } finally {
                    slots.release();
                }
            });
        }
        return claimed.size();
    }

    /**
     * Runs everything due now on the calling thread, until nothing is due. For tests and tools:
     * deterministic, and with a fixed clock, finite.
     */
    public int runDue() {
        int total = 0;
        while (true) {
            Instant now = clock.instant();
            List<Claimed> claimed = runtime.claim(now, 20, owner, now.plus(props.lease()));
            if (claimed.isEmpty()) {
                return total;
            }
            claimed.forEach(this::run);
            total += claimed.size();
        }
    }

    /** Runs one claimed instance until it waits or ends. */
    public void run(Claimed claimed) {
        Claimed c = claimed;
        for (int i = 0; i < props.maxStepsPerClaim(); i++) {
            Instant now = clock.instant();
            Outcome outcome;
            try {
                outcome = steps.run(c, now);
            } catch (RuntimeException e) {
                // A bug or an unexpected failure: treated as retryable, so it fails the instance
                // only after maxAttempts, with the error recorded.
                log.warn("Step {} of instance {} threw", c.currentStep(), c.id(), e);
                outcome = new Outcome.Retry(e.getClass().getSimpleName() + ": " + e.getMessage(), null);
            }
            Claimed current = c;
            String step = c.currentStep();
            boolean held;
            switch (outcome) {
                case Outcome.Advance a -> {
                    held = runtime.checkpoint(current, jdbc -> {
                        jdbc.sql("""
                                        update workflow_instances set current_step = ?, step_entered_at = ?, attempts = 0,
                                               last_error = null, updated_at = ? where id = ?""")
                                .params(a.next(), ts(now), ts(now), current.id()).update();
                        history(jdbc, current.id(), step, "STEP_COMPLETED", a.note() + " -> " + a.next(), now);
                    });
                    if (held) {
                        c = c.advancedTo(a.next(), now);
                        continue;
                    }
                }
                case Outcome.Complete done -> held = finish(current, "COMPLETED", step, "COMPLETED", null, now);
                case Outcome.Fail f -> held = finish(current, "FAILED", step, "FAILED", f.error(), now);
                case Outcome.Sleep s -> held = runtime.checkpoint(current, jdbc -> {
                    release(jdbc, current.id(), "PENDING", s.until(), now);
                    if (s.note() != null) {
                        history(jdbc, current.id(), step, "TIMER_SET", s.note(), now);
                    }
                });
                case Outcome.Await w -> held = runtime.checkpoint(current, jdbc -> {
                    // Under the row lock: a decision that arrived while this step ran wakes it now.
                    boolean decided = jdbc.sql("select exists (select 1 from approvals where instance_id = ? and step_id = ? and status <> 'PENDING')")
                            .params(current.id(), step).query(Boolean.class).single();
                    release(jdbc, current.id(), decided ? "PENDING" : "WAITING", decided ? now : w.deadline(), now);
                    if (w.note() != null) {
                        history(jdbc, current.id(), step, "WAITING", w.note(), now);
                    }
                });
                case Outcome.Retry r -> {
                    int failures = current.attempts() + 1;
                    if (failures >= props.maxAttempts()) {
                        held = finish(current, "FAILED", step, "FAILED",
                                "gave up after " + failures + " attempts: " + r.error(), now);
                    } else {
                        Duration delay = r.after() != null ? r.after() : props.backoff(failures);
                        Instant at = now.plus(delay);
                        held = runtime.checkpoint(current, jdbc -> {
                            jdbc.sql("update workflow_instances set attempts = ?, last_error = ? where id = ?")
                                    .params(failures, truncate(r.error()), current.id()).update();
                            release(jdbc, current.id(), "PENDING", at, now);
                            history(jdbc, current.id(), step, "RETRY_SCHEDULED",
                                    "attempt " + failures + " failed: " + r.error() + "; next try at " + at, now);
                        });
                    }
                }
            }
            if (!held) {
                log.warn("Lost the lease on instance {} (step {}): another worker took over; discarding this result",
                        c.id(), c.currentStep());
            }
            return;
        }
        // Many steps in one claim: hand it back so other instances get a turn.
        Claimed current = c;
        Instant now = clock.instant();
        runtime.checkpoint(current, jdbc -> release(jdbc, current.id(), "PENDING", now, now));
    }

    private boolean finish(Claimed c, String status, String step, String kind, String error, Instant now) {
        return runtime.checkpoint(c, jdbc -> {
            jdbc.sql("""
                            update workflow_instances set status = ?, lease_token = null, lease_owner = null, due_at = null,
                                   last_error = coalesce(?, last_error), completed_at = ?, updated_at = ? where id = ?""")
                    .params(status, truncate(error), ts(now), ts(now), c.id()).update();
            history(jdbc, c.id(), step, kind, error, now);
        });
    }

    private static void release(org.springframework.jdbc.core.simple.JdbcClient jdbc, UUID id, String status, Instant dueAt,
            Instant now) {
        jdbc.sql("""
                        update workflow_instances set status = ?, due_at = ?, lease_token = null, lease_owner = null,
                               updated_at = ? where id = ?""")
                .params(status, ts(dueAt), ts(now), id).update();
    }

    @Override
    public void destroy() {
        pool.shutdown();
    }

    private static String hostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "engine";
        }
    }
}
