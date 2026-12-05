package com.workflow.engine;

import static com.workflow.engine.InstanceRuntime.history;
import static com.workflow.engine.InstanceRuntime.truncate;
import static com.workflow.engine.InstanceRuntime.ts;

import com.workflow.db.DbScope;
import com.workflow.engine.InstanceRuntime.Checkpointed;
import com.workflow.engine.InstanceRuntime.Claimed;
import com.workflow.engine.InstanceRuntime.Compensation;
import com.workflow.metrics.WorkflowMetrics;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Runs workflow instances. Any number of engine nodes can run side by side: they share nothing
 * but the database, claim work with {@code SKIP LOCKED}, and fence each other out with lease
 * tokens (see {@link InstanceRuntime}).
 *
 * <p>An instance runs step after step in one claim until it must wait (a timer, an approval),
 * retry, fail or finish, checkpointing after every step. A crash therefore repeats at most the
 * step that was in progress, and steps are written to be safe to repeat.
 *
 * <p><b>Sagas.</b> Steps with effects that can be undone (ledger transfers) record how in the
 * same checkpoint. If the instance then fails or is cancelled, it compensates: undoes those
 * steps newest first, each retried like any step, and only then ends.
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
    private final WorkflowMetrics metrics;
    private final WorkSignal signal;
    /** Whether the last poll filled every free worker: more may be due, so a freed worker should poll again at once. */
    private volatile boolean saturated;

    /** For tests that drive the engine themselves: nothing waits on its signal. */
    public Engine(InstanceRuntime runtime, Steps steps, EngineProperties props, Clock clock) {
        this(runtime, steps, props, clock, new WorkSignal());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public Engine(InstanceRuntime runtime, Steps steps, EngineProperties props, Clock clock, WorkSignal signal) {
        this.signal = signal;
        this.runtime = runtime;
        this.metrics = runtime.metrics();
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

    public WorkSignal signal() {
        return signal;
    }

    /**
     * One poll (the poller calls this): claims as many due instances as there are free workers.
     * If that fills them all, there may be more due, so each worker signals the poller when it
     * finishes; otherwise the poller waits for its tick or a signal that new work arrived.
     */
    public int poll() {
        int free = slots.availablePermits();
        if (free == 0) {
            return 0;
        }
        Instant now = clock.instant();
        List<Claimed> claimed = runtime.claim(now, free, owner, now.plus(props.lease()));
        saturated = claimed.size() == free;
        for (Claimed c : claimed) {
            slots.acquireUninterruptibly();
            pool.execute(() -> {
                try {
                    run(c);
                } finally {
                    slots.release();
                    if (saturated) {
                        signal.signal();
                    }
                }
            });
        }
        return claimed.size();
    }

    /**
     * Runs everything due now on the calling thread, until nothing more can be claimed. For tests
     * and tools: deterministic, and with a fixed clock, finite.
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

    /**
     * Runs one claimed instance until it waits or ends, in its tenant's database scope: the
     * steps and checkpoints of one tenant's workflow can't read or write another tenant's rows.
     */
    public void run(Claimed claimed) {
        DbScope.asTenant(claimed.tenantId(), () -> {
            if (claimed.compensatingFor() != null) {
                compensate(claimed);
            } else if (claimed.cancelRequested()) {
                // Cancelled while its previous worker held it: stop before running anything.
                runtime.checkpoint(claimed, jdbc -> {});
            } else {
                forward(claimed);
            }
        });
    }

    private void forward(Claimed claimed) {
        Claimed c = claimed;
        for (int i = 0; i < props.maxStepsPerClaim(); i++) {
            Instant now = clock.instant();
            Outcome outcome;
            long started = System.nanoTime();
            try {
                outcome = steps.run(c, now);
            } catch (RuntimeException e) {
                // A bug or an unexpected failure: treated as retryable, so it fails the instance
                // only after maxAttempts, with the error recorded.
                log.warn("Step {} of instance {} threw", c.currentStep(), c.id(), e);
                outcome = new Outcome.Retry(e.getClass().getSimpleName() + ": " + e.getMessage(), null);
            }
            metrics.step(stepType(c), outcomeName(outcome), Duration.ofNanos(System.nanoTime() - started));
            Claimed current = c;
            String step = c.currentStep();
            Checkpointed result;
            switch (outcome) {
                case Outcome.Advance a -> {
                    result = runtime.checkpoint(current, jdbc -> {
                        jdbc.sql("""
                                        update workflow_instances set current_step = ?, step_entered_at = ?, attempts = 0,
                                               last_error = null, updated_at = ? where id = ?""")
                                .params(a.next(), ts(now), ts(now), current.id()).update();
                        if (a.undo() != null) {
                            InstanceRuntime.recordCompensation(jdbc, current.id(), step, a.undo(), now);
                        }
                        history(jdbc, current.id(), step, "STEP_COMPLETED", a.note() + " -> " + a.next(), now);
                    });
                    if (result == Checkpointed.HELD) {
                        c = c.advancedTo(a.next(), now);
                        continue;
                    }
                }
                case Outcome.Complete done -> result = runtime.checkpoint(current, jdbc -> {
                    end(jdbc, current.id(), "COMPLETED", now);
                    history(jdbc, current.id(), step, "COMPLETED", null, now);
                    runtime.ended(jdbc, current.id(), "COMPLETED", now);
                });
                case Outcome.Fail f -> result = runtime.checkpoint(current,
                        jdbc -> runtime.stop(jdbc, current.id(), "FAILED", f.error(), f.error(), now));
                case Outcome.Sleep s -> result = runtime.checkpoint(current, jdbc -> {
                    release(jdbc, current.id(), "PENDING", s.until(), now);
                    if (s.note() != null) {
                        history(jdbc, current.id(), step, "TIMER_SET", s.note(), now);
                    }
                });
                case Outcome.Await w -> result = runtime.checkpoint(current, jdbc -> {
                    // Under the row lock: a decision that arrived while this step ran wakes it now.
                    boolean decided = jdbc.sql("select exists (select 1 from approvals where instance_id = ? and step_id = ? and status <> 'PENDING')")
                            .params(current.id(), step).query(Boolean.class).single();
                    release(jdbc, current.id(), decided ? "PENDING" : "WAITING", decided ? now : w.deadline(), now);
                    if (w.note() != null) {
                        history(jdbc, current.id(), step, "WAITING", w.note(), now);
                    }
                });
                case Outcome.Retry r -> result = retry(current, step, r.error(), r.after(), now, false);
            }
            if (result == Checkpointed.LOST) {
                lost(c);
            }
            return;
        }
        yieldTurn(c);
    }

    /** Undoes completed steps newest first, then ends the instance as it was going to end. */
    private void compensate(Claimed claimed) {
        Claimed c = claimed;
        for (int i = 0; i < props.maxStepsPerClaim(); i++) {
            Instant now = clock.instant();
            Optional<Compensation> next = runtime.nextCompensation(c);
            Claimed current = c;
            String step = c.currentStep();
            if (next.isEmpty()) {
                Checkpointed result = runtime.checkpoint(current, jdbc -> {
                    history(jdbc, current.id(), step, "COMPENSATED", "every completed step was undone", now);
                    end(jdbc, current.id(), current.compensatingFor(), now);
                    history(jdbc, current.id(), step, current.compensatingFor(), "after compensation", now);
                    runtime.ended(jdbc, current.id(), current.compensatingFor(), now);
                });
                if (result == Checkpointed.LOST) {
                    lost(c);
                }
                return;
            }
            Compensation undo = next.get();
            Outcome.Compensated outcome;
            try {
                outcome = steps.compensate(c, undo.stepId(), undo.action(), undo.transactionId());
            } catch (RuntimeException e) {
                log.warn("Compensating step {} of instance {} threw", undo.stepId(), c.id(), e);
                outcome = new Outcome.Compensated.Retry(e.getClass().getSimpleName() + ": " + e.getMessage(), null);
            }
            Checkpointed result;
            switch (outcome) {
                case Outcome.Compensated.Done d -> {
                    result = runtime.checkpoint(current, jdbc -> {
                        jdbc.sql("update compensations set status = 'DONE', done_at = ? where id = ?")
                                .params(ts(now), undo.id()).update();
                        jdbc.sql("update workflow_instances set attempts = 0, updated_at = ? where id = ?")
                                .params(ts(now), current.id()).update();
                        history(jdbc, current.id(), undo.stepId(), "UNDONE", d.note(), now);
                        WorkflowMetrics.afterCommit(() -> metrics.compensation("undone"));
                    });
                    if (result == Checkpointed.HELD) {
                        c = c.withAttempts(0);
                        continue;
                    }
                }
                case Outcome.Compensated.Retry r ->
                        result = retry(current, undo.stepId(), "undoing " + undo.stepId() + ": " + r.error(), r.after(), now, true);
                case Outcome.Compensated.Stuck s -> result = runtime.checkpoint(current, jdbc -> stuck(jdbc, current, undo, s.error(), now));
            }
            if (result == Checkpointed.LOST) {
                lost(c);
            }
            return;
        }
        yieldTurn(c);
    }

    /**
     * Schedules another attempt with exponential backoff, or gives up. Giving up on a forward step
     * fails the instance (compensating first); giving up on a compensation leaves it for a person.
     */
    private Checkpointed retry(Claimed c, String step, String error, Duration after, Instant now, boolean compensating) {
        int failures = c.attempts() + 1;
        if (failures >= props.maxAttempts()) {
            String gaveUp = "gave up after " + failures + " attempts: " + error;
            return runtime.checkpoint(c, jdbc -> {
                if (compensating) {
                    stuck(jdbc, c, null, gaveUp, now);
                } else {
                    runtime.stop(jdbc, c.id(), "FAILED", gaveUp, gaveUp, now);
                }
            });
        }
        Duration delay = after != null ? after : props.backoff(failures);
        Instant at = now.plus(delay);
        return runtime.checkpoint(c, jdbc -> {
            // While compensating, last_error keeps the failure that started it.
            jdbc.sql("update workflow_instances set attempts = ?, last_error = case when ? then last_error else ? end where id = ?")
                    .params(failures, compensating, truncate(error), c.id()).update();
            release(jdbc, c.id(), "PENDING", at, now);
            history(jdbc, c.id(), step, "RETRY_SCHEDULED", "attempt " + failures + " failed: " + error + "; next try at " + at, now);
            WorkflowMetrics.afterCommit(() -> metrics.retry(compensating ? "compensation" : "step"));
        });
    }

    /** A compensation that can't be done automatically: FAILED, and the timeline says what is left. */
    private void stuck(JdbcClient jdbc, Claimed c, Compensation undo, String error, Instant now) {
        long left = jdbc.sql("select count(*) from compensations where instance_id = ? and status = 'RECORDED'")
                .param(c.id()).query(Long.class).single();
        String detail = error + "; " + left + " step" + (left == 1 ? "" : "s")
                + " not undone: needs an operator";
        jdbc.sql("update workflow_instances set last_error = ? where id = ?")
                .params(truncate("compensation failed: " + detail), c.id()).update();
        end(jdbc, c.id(), "FAILED", now);
        history(jdbc, c.id(), undo == null ? c.currentStep() : undo.stepId(), "COMPENSATION_FAILED", detail, now);
        runtime.ended(jdbc, c.id(), "FAILED", now);
        WorkflowMetrics.afterCommit(() -> metrics.compensation("stuck"));
    }

    private static String stepType(Claimed c) {
        return c.definition().steps().stream().filter(s -> s.id().equals(c.currentStep())).map(s -> s.type())
                .findFirst().orElse("unknown");
    }

    private static String outcomeName(Outcome o) {
        return switch (o) {
            case Outcome.Advance a -> "advance";
            case Outcome.Complete c -> "complete";
            case Outcome.Sleep s -> "sleep";
            case Outcome.Await w -> "await";
            case Outcome.Retry r -> "retry";
            case Outcome.Fail f -> "fail";
        };
    }

    private void lost(Claimed c) {
        log.warn("Lost the lease on instance {} (step {}): another worker took over; discarding this result",
                c.id(), c.currentStep());
    }

    /** Many steps in one claim: hand it back so other instances get a turn. */
    private void yieldTurn(Claimed c) {
        Instant now = clock.instant();
        runtime.checkpoint(c, jdbc -> release(jdbc, c.id(), "PENDING", now, now));
    }

    private static void end(JdbcClient jdbc, UUID id, String status, Instant now) {
        jdbc.sql("""
                        update workflow_instances set status = ?, lease_token = null, lease_owner = null, due_at = null,
                               completed_at = ?, updated_at = ? where id = ?""")
                .params(status, ts(now), ts(now), id).update();
    }

    private static void release(JdbcClient jdbc, UUID id, String status, Instant dueAt, Instant now) {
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
