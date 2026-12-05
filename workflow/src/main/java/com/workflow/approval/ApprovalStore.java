package com.workflow.approval;

import static com.workflow.engine.InstanceRuntime.ts;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ApprovalStore {

    static final String COLUMNS = "id, instance_id, step_id, assignee, status, due_at, decided_by, comment, created_at, decided_at";

    private final JdbcClient jdbc;

    public ApprovalStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Approval> find(UUID instanceId, String stepId) {
        return jdbc.sql("select " + COLUMNS + " from approvals where instance_id = ? and step_id = ?")
                .params(instanceId, stepId).query(Approval.class).optional();
    }

    /** Creates the task for this step, or returns the existing one (a re-run after a crash). */
    public Approval open(UUID tenantId, UUID instanceId, String stepId, String assignee, Instant dueAt, Instant now) {
        jdbc.sql("""
                        insert into approvals (id, tenant_id, instance_id, step_id, assignee, status, due_at, created_at)
                        values (?, ?, ?, ?, ?, 'PENDING', ?, ?)
                        on conflict (instance_id, step_id) do nothing""")
                .params(UUID.randomUUID(), tenantId, instanceId, stepId, assignee, ts(dueAt), ts(now)).update();
        return find(instanceId, stepId).orElseThrow();
    }

    /** Marks it expired if nobody decided first; false if a decision won the race. */
    public boolean expire(UUID id, Instant now) {
        return jdbc.sql("update approvals set status = 'EXPIRED', decided_at = ? where id = ? and status = 'PENDING'")
                .params(ts(now), id).update() == 1;
    }

    public Approval byId(UUID tenantId, UUID id) {
        return jdbc.sql("select " + COLUMNS + " from approvals where id = ? and tenant_id = ?")
                .params(id, tenantId).query(Approval.class).optional()
                .orElseThrow(() -> new java.util.NoSuchElementException("No approval " + id + "."));
    }

    public List<Approval> list(UUID tenantId, String status, int limit) {
        return jdbc.sql("select " + COLUMNS + " from approvals where tenant_id = ? and (cast(? as varchar) is null or status = ?)"
                        + " order by created_at desc, id desc limit ?")
                .params(tenantId, status, status, limit).query(Approval.class).list();
    }
}
