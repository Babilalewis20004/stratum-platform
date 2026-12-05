package com.workflow.instance;

import static com.workflow.engine.InstanceRuntime.history;
import static com.workflow.engine.InstanceRuntime.ts;

import com.workflow.engine.InstanceRuntime;
import java.time.Clock;
import java.time.Instant;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Changes people make to instances: deciding approvals and cancelling. Each locks the instance
 * row first, the same lock every engine checkpoint takes, so a decision and the engine can never
 * interleave: either the engine sees the decision, or the decision sees the instance waiting and
 * wakes it.
 */
@Service
public class InstanceCommands {

    public static class StateConflictException extends RuntimeException {
        public StateConflictException(String message) {
            super(message);
        }
    }

    private final JdbcClient jdbc;
    private final Clock clock;
    private final InstanceRuntime runtime;
    private final com.workflow.engine.WorkSignal signal;

    public InstanceCommands(JdbcClient jdbc, Clock clock, InstanceRuntime runtime, com.workflow.engine.WorkSignal signal) {
        this.signal = signal;
        this.jdbc = jdbc;
        this.clock = clock;
        this.runtime = runtime;
    }

    @Transactional
    public void decide(UUID tenantId, UUID approvalId, boolean approve, String decidedBy, String comment) {
        UUID instanceId = jdbc.sql("select instance_id from approvals where id = ? and tenant_id = ?")
                .params(approvalId, tenantId).query(UUID.class).optional()
                .orElseThrow(() -> new NoSuchElementException("No approval " + approvalId + "."));
        lockInstance(instanceId);
        Instant now = clock.instant();
        String status = approve ? "APPROVED" : "REJECTED";
        int decided = jdbc.sql("""
                        update approvals set status = ?, decided_by = ?, comment = ?, decided_at = ?
                         where id = ? and status = 'PENDING'""")
                .params(status, decidedBy, comment, ts(now), approvalId).update();
        if (decided == 0) {
            String current = jdbc.sql("select status from approvals where id = ?").param(approvalId).query(String.class).single();
            throw new StateConflictException("Approval " + approvalId + " is already " + current + ".");
        }
        String step = jdbc.sql("select step_id from approvals where id = ?").param(approvalId).query(String.class).single();
        history(jdbc, instanceId, step, "APPROVAL_DECIDED",
                status.toLowerCase() + " by " + decidedBy + (comment == null ? "" : ": " + comment), now);
        // Wake it if it is waiting; if the engine is mid-step, its checkpoint sees the decision.
        int woken = jdbc.sql("update workflow_instances set status = 'PENDING', due_at = ?, updated_at = ? where id = ? and status = 'WAITING'")
                .params(ts(now), ts(now), instanceId).update();
        if (woken == 1) {
            signal.signalAfterCommit();
        }
    }

    /**
     * Cancels an instance. If it is waiting or pending, at once: its open approvals close, and if
     * it has completed steps to undo it compensates first. If a worker is running a step right
     * now, the cancel is recorded and applied at that worker's next checkpoint, after the step's
     * effect is recorded, so nothing the step did escapes compensation. Returns true if it took
     * effect at once, false if it was only requested.
     */
    @Transactional
    public boolean cancel(UUID tenantId, UUID instanceId, String reason) {
        record Row(String status, String compensatingFor, boolean cancelRequested, String currentStep) {}
        Row row = jdbc.sql("""
                        select status, compensating_for, cancel_requested, current_step
                          from workflow_instances where id = ? and tenant_id = ? for update""")
                .params(instanceId, tenantId).query(Row.class).optional()
                .orElseThrow(() -> new NoSuchElementException("No workflow instance " + instanceId + "."));
        if (row.status().equals("COMPLETED") || row.status().equals("FAILED") || row.status().equals("CANCELLED")) {
            throw new StateConflictException("Instance " + instanceId + " is already " + row.status() + ".");
        }
        if (row.compensatingFor() != null) {
            throw new StateConflictException("Instance " + instanceId + " is already stopping: it is undoing its completed steps.");
        }
        if (row.cancelRequested()) {
            return false; // asked before; still waiting for the running step
        }
        Instant now = clock.instant();
        if (row.status().equals("RUNNING")) {
            jdbc.sql("update workflow_instances set cancel_requested = true, updated_at = ? where id = ?")
                    .params(ts(now), instanceId).update();
            history(jdbc, instanceId, row.currentStep(), "CANCEL_REQUESTED",
                    reason + "; takes effect when the running step finishes", now);
            return false;
        }
        runtime.stop(jdbc, instanceId, "CANCELLED", reason, null, now);
        signal.signalAfterCommit(); // if it has steps to undo, it is due now
        return true;
    }

    private void lockInstance(UUID id) {
        jdbc.sql("select id from workflow_instances where id = ? for update").param(id).query(UUID.class).single();
    }
}
