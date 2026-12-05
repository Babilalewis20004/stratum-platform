package com.workflow.instance;

import static com.workflow.engine.InstanceRuntime.history;
import static com.workflow.engine.InstanceRuntime.ts;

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

    public InstanceCommands(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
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
        jdbc.sql("update workflow_instances set status = 'PENDING', due_at = ?, updated_at = ? where id = ? and status = 'WAITING'")
                .params(ts(now), ts(now), instanceId).update();
    }

    @Transactional
    public void cancel(UUID tenantId, UUID instanceId, String reason) {
        String status = jdbc.sql("select status from workflow_instances where id = ? and tenant_id = ? for update")
                .params(instanceId, tenantId).query(String.class).optional()
                .orElseThrow(() -> new NoSuchElementException("No workflow instance " + instanceId + "."));
        if (status.equals("COMPLETED") || status.equals("FAILED") || status.equals("CANCELLED")) {
            throw new StateConflictException("Instance " + instanceId + " is already " + status + ".");
        }
        Instant now = clock.instant();
        // Clearing the lease fences out a worker that is mid-step: its next checkpoint is refused.
        jdbc.sql("""
                        update workflow_instances set status = 'CANCELLED', lease_token = null, lease_owner = null, due_at = null,
                               completed_at = ?, updated_at = ? where id = ?""")
                .params(ts(now), ts(now), instanceId).update();
        jdbc.sql("update approvals set status = 'CANCELLED', decided_at = ? where instance_id = ? and status = 'PENDING'")
                .params(ts(now), instanceId).update();
        String step = jdbc.sql("select current_step from workflow_instances where id = ?").param(instanceId)
                .query(String.class).single();
        history(jdbc, instanceId, step, "CANCELLED", reason, now);
    }

    private void lockInstance(UUID id) {
        jdbc.sql("select id from workflow_instances where id = ? for update").param(id).query(UUID.class).single();
    }
}
