package com.workflow.engine;

import com.workflow.metrics.WorkflowMetrics;
import java.time.Duration;
import org.springframework.stereotype.Component;

/**
 * Tells this node's poller that work may be due now, so it claims at once instead of at its next
 * tick. Only a hint, and only local: an instance another node made due waits for this node's
 * tick (or that node's own poller), and the tick still finds everything a missed signal would
 * have. Timers and retries come due by the clock, so the tick finds those.
 */
@Component
public class WorkSignal {

    private final Object lock = new Object();
    private boolean signalled; // guarded by lock

    public void signal() {
        synchronized (lock) {
            signalled = true;
            lock.notifyAll();
        }
    }

    /** After the current transaction commits (at once without one): what it made due is visible by then. */
    public void signalAfterCommit() {
        WorkflowMetrics.afterCommit(this::signal);
    }

    /** Waits for a signal, at most {@code max}; returns whether one came. Consumes it. */
    public boolean await(Duration max) throws InterruptedException {
        long deadline = System.nanoTime() + max.toNanos();
        synchronized (lock) {
            while (!signalled) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    return false;
                }
                lock.wait(Math.max(1, left / 1_000_000));
            }
            signalled = false;
            return true;
        }
    }
}
