package com.workflow.engine;

import com.workflow.db.DbScope;
import com.workflow.definition.DefinitionJson;
import com.workflow.definition.WorkflowDefinition;
import com.workflow.metrics.WorkflowMetrics;
import java.time.Duration;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The engine's persistence: claiming due instances and checkpointing their progress.
 *
 * <p><b>Leases, not long transactions.</b> A claim marks instances RUNNING with a fresh
 * {@code lease_token} and a lease expiry, and commits at once; no row lock is held while a step
 * calls the ledger. Every checkpoint then locks the row and checks that the token is still
 * there. If this worker stalled past its lease, another worker has re-claimed the instance with
 * a new token, and the stale worker's write is refused ({@link Checkpointed#LOST}).
 * That is what makes "at most one worker's result counts" hold, even when two run at once.
 *
 * <p><b>Quotas and fairness.</b> A tenant may have at most {@code max_concurrent} instances
 * leased at once, across every node, and the claim deals due work out round-robin across
 * tenants, so one tenant's backlog can't starve the others (see {@link #claim}).
 */
@Repository
public class InstanceRuntime {

    /** A claimed instance, with everything a step needs. */
    public record Claimed(UUID id, UUID tenantId, UUID leaseToken, String previousStatus, String currentStep,
                          Instant stepEnteredAt, int attempts, String definitionName, int definitionVersion,
                          WorkflowDefinition definition, UUID eventId, UUID aggregateId, JsonNode payload,
                          String compensatingFor, boolean cancelRequested) {

        Claimed advancedTo(String step, Instant at) {
            return new Claimed(id, tenantId, leaseToken, previousStatus, step, at, 0, definitionName, definitionVersion,
                    definition, eventId, aggregateId, payload, compensatingFor, cancelRequested);
        }

        Claimed withAttempts(int n) {
            return new Claimed(id, tenantId, leaseToken, previousStatus, currentStep, stepEnteredAt, n, definitionName,
                    definitionVersion, definition, eventId, aggregateId, payload, compensatingFor, cancelRequested);
        }

        WorkflowDefinition.Step step() {
            return definition.steps().stream().filter(s -> s.id().equals(currentStep)).findFirst()
                    .orElseThrow(() -> new IllegalStateException("instance " + id + " is on unknown step " + currentStep));
        }
    }

    /** A step's effect still to undo if the instance fails or is cancelled. */
    public record Compensation(long id, String stepId, String action, UUID transactionId) {}

    /** One locked transaction on a claimed instance. */
    @FunctionalInterface
    public interface Checkpoint {
        void apply(JdbcClient jdbc);
    }

    public enum Checkpointed {
        /** Written; the worker still holds the lease and may carry on. */
        HELD,
        /** Nothing written: another worker took the instance over (or it was stopped meanwhile). */
        LOST,
        /** Written, and then a cancel that arrived during the step was honoured: the worker must stop. */
        STOPPED
    }

    private static final String CLAIMABLE = "('PENDING', 'WAITING', 'RUNNING')";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final DefinitionJson definitions;
    private final JsonMapper json;
    private final Clock clock;
    private final WorkflowMetrics metrics;

    public InstanceRuntime(JdbcClient jdbc, TransactionTemplate tx, DefinitionJson definitions, JsonMapper json,
            Clock clock, WorkflowMetrics metrics) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.definitions = definitions;
        this.json = json;
        this.clock = clock;
        this.metrics = metrics;
    }

    public WorkflowMetrics metrics() {
        return metrics;
    }

    public static OffsetDateTime ts(Instant i) {
        return i == null ? null : i.atOffset(ZoneOffset.UTC);
    }

    /**
     * Claims up to {@code limit} due instances: PENDING or WAITING whose time has come, and
     * RUNNING whose lease expired (their worker died). In one transaction:
     * <ol>
     *   <li>Lock the rows of the tenants with due work, {@code SKIP LOCKED}. Every claimer does
     *       this first, so claims for one tenant never overlap: its running count can't change
     *       underneath, and the quota holds exactly across any number of nodes. A tenant another
     *       node is claiming for right now is skipped, not waited for.</li>
     *   <li>Give each tenant its free slots ({@code max_concurrent} minus its live leases).</li>
     *   <li>Deal round-robin: every tenant's oldest due instance first (oldest of those first),
     *       then every tenant's second, and so on. A tenant with 10,000 due instances gets the
     *       same turn as one with 2.</li>
     *   <li>Lease them, {@code SKIP LOCKED} (an instance a person is deciding on right now waits
     *       for the next poll).</li>
     * </ol>
     */
    public List<Claimed> claim(Instant now, int limit, String owner, Instant leaseUntil) {
        long started = System.nanoTime();
        List<Claimed> claimed = DbScope.asSystem(() -> claimTx(now, limit, owner, leaseUntil));
        metrics.claimed(claimed.size(), Duration.ofNanos(System.nanoTime() - started));
        return claimed;
    }

    private List<Claimed> claimTx(Instant now, int limit, String owner, Instant leaseUntil) {
        return tx.execute(status -> {
            List<UUID> locked = jdbc.sql("""
                            select t.id from tenants t
                             where exists (select 1 from workflow_instances i
                                            where i.tenant_id = t.id and i.status in %s and i.due_at <= ?)
                               for no key update of t skip locked""".formatted(CLAIMABLE))
                    .param(ts(now)).query(UUID.class).list();
            if (locked.isEmpty()) {
                return List.<Claimed>of();
            }
            // A separate statement, so a fresh snapshot: under READ COMMITTED a statement sees what was
            // committed when it started. Counted in the locking statement above, the leases of a claim
            // that committed after that snapshot but just before we took its tenant lock would be
            // invisible, and the quota would overrun (the eight-engine test caught exactly this).
            // Counted here, after the lock is held, they show.
            record Slots(UUID id, int free) {}
            List<Slots> tenants = jdbc.sql("""
                            select t.id,
                                   (t.max_concurrent - (select count(*) from workflow_instances r
                                                         where r.tenant_id = t.id and r.status = 'RUNNING' and r.due_at > ?))::int as free
                              from tenants t where t.id = any(?)""")
                    .params(ts(now), locked.toArray(UUID[]::new)).query(Slots.class).list()
                    .stream().filter(s -> s.free() > 0).toList();
            if (tenants.isEmpty()) {
                return List.<Claimed>of();
            }
            List<UUID> picked = jdbc.sql("""
                            select c.id
                              from unnest(?::uuid[], ?::int[]) as s(tenant_id, free)
                              cross join lateral (
                                    select i.id, i.due_at from workflow_instances i
                                     where i.tenant_id = s.tenant_id and i.status in %s and i.due_at <= ?
                                     order by i.due_at, i.id
                                     limit least(s.free, ?)) c
                             order by row_number() over (partition by s.tenant_id order by c.due_at, c.id), c.due_at, c.id
                             limit ?""".formatted(CLAIMABLE))
                    .params(tenants.stream().map(Slots::id).toArray(UUID[]::new),
                            tenants.stream().map(Slots::free).toArray(Integer[]::new), ts(now), limit, limit)
                    .query(UUID.class).list();
            if (picked.isEmpty()) {
                return List.<Claimed>of();
            }

            record Row(UUID id, String previousStatus, String previousOwner, java.time.OffsetDateTime previousDue) {}
            List<Row> rows = jdbc.sql("""
                            update workflow_instances w
                               set status = 'RUNNING', lease_token = gen_random_uuid(), lease_owner = ?, due_at = ?, updated_at = ?
                              from (select id, status as previous_status, lease_owner as previous_owner, due_at as previous_due
                                      from workflow_instances
                                     where id = any(?) and status in %s and due_at <= ?
                                       for update skip locked) c
                             where w.id = c.id
                            returning w.id, c.previous_status, c.previous_owner, c.previous_due""".formatted(CLAIMABLE))
                    .params(owner, ts(leaseUntil), ts(now), picked.toArray(UUID[]::new), ts(now))
                    .query(Row.class).list();
            if (rows.isEmpty()) {
                return List.<Claimed>of();
            }
            for (Row r : rows) {
                if ("RUNNING".equals(r.previousStatus())) {
                    // Its worker died or stalled past the lease: say so in the timeline.
                    jdbc.sql("insert into instance_history (instance_id, step_id, kind, detail, at) "
                                    + "select id, current_step, 'RECOVERED', ?, ? from workflow_instances where id = ?")
                            .params("lease of " + r.previousOwner() + " expired; resumed by " + owner, ts(now), r.id())
                            .update();
                    WorkflowMetrics.afterCommit(metrics::recovered);
                } else {
                    // How long it sat due before a worker took it: the engine's own queueing delay.
                    Duration waited = Duration.between(r.previousDue().toInstant(), now);
                    WorkflowMetrics.afterCommit(() -> metrics.claimDelay(waited));
                }
            }
            Map<UUID, String> previous = new HashMap<>();
            rows.forEach(r -> previous.put(r.id(), r.previousStatus()));
            return jdbc.sql("""
                            select i.id, i.tenant_id, i.lease_token, i.current_step, i.step_entered_at, i.attempts,
                                   i.compensating_for, i.cancel_requested,
                                   d.name, d.version, d.definition::text as definition,
                                   e.event_id, e.aggregate_id, e.payload::text as payload
                              from workflow_instances i
                              join workflow_definitions d on d.id = i.definition_id
                              join inbox_events e on e.event_id = i.event_id
                             where i.id = any(?)""")
                    .param(rows.stream().map(Row::id).toArray(UUID[]::new))
                    .query((rs, n) -> claimed(rs, previous.get(rs.getObject("id", UUID.class)))).list();
        });
    }

    private Claimed claimed(ResultSet rs, String previousStatus) throws SQLException {
        return new Claimed(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                rs.getObject("lease_token", UUID.class), previousStatus, rs.getString("current_step"),
                rs.getObject("step_entered_at", OffsetDateTime.class).toInstant(), rs.getInt("attempts"),
                rs.getString("name"), rs.getInt("version"), definitions.readStored(rs.getString("definition")),
                rs.getObject("event_id", UUID.class), rs.getObject("aggregate_id", UUID.class),
                json.readTree(rs.getString("payload")), rs.getString("compensating_for"), rs.getBoolean("cancel_requested"));
    }

    /**
     * Runs {@code change} in a transaction holding the instance's row lock, if this worker still
     * holds the lease ({@link Checkpointed#LOST} otherwise, changing nothing). Runs in the
     * instance's tenant scope: whatever the change does, Postgres lets it touch only that tenant.
     *
     * <p>If someone asked to cancel the instance while the step ran, the change is written first
     * (so a ledger transfer the step made is recorded, and will be undone), then the cancel is
     * applied ({@link Checkpointed#STOPPED}).
     */
    public Checkpointed checkpoint(Claimed c, Checkpoint change) {
        return DbScope.asTenant(c.tenantId(), () -> tx.execute(status -> {
            record Lock(boolean held, boolean cancelRequested, String compensatingFor) {}
            Lock lock = jdbc.sql("""
                            select status = 'RUNNING' and lease_token = ? as held, cancel_requested, compensating_for
                              from workflow_instances where id = ? for update""")
                    .params(c.leaseToken(), c.id()).query(Lock.class).optional().orElse(new Lock(false, false, null));
            if (!lock.held()) {
                return Checkpointed.LOST;
            }
            change.apply(jdbc);
            if (lock.cancelRequested() && lock.compensatingFor() == null) {
                // Unless the change itself already ended it or started compensating.
                boolean stopping = jdbc.sql("""
                                select status in ('COMPLETED', 'FAILED', 'CANCELLED') or compensating_for is not null
                                  from workflow_instances where id = ?""")
                        .param(c.id()).query(Boolean.class).single();
                if (!stopping) {
                    stop(jdbc, c.id(), "CANCELLED", "cancelled, as requested, once the running step had finished", null,
                            clock.instant());
                }
                return Checkpointed.STOPPED;
            }
            return Checkpointed.HELD;
        }));
    }

    /**
     * Ends an instance as FAILED or CANCELLED, under its row lock. Its open approvals are
     * cancelled. If it has completed steps to undo, it doesn't end yet: it starts compensating
     * (PENDING, due now) and ends as {@code finalStatus} once every step is undone.
     */
    public void stop(JdbcClient jdbc, UUID id, String finalStatus, String detail, String error, Instant now) {
        jdbc.sql("update approvals set status = 'CANCELLED', decided_at = ? where instance_id = ? and status = 'PENDING'")
                .params(ts(now), id).update();
        String step = jdbc.sql("select current_step from workflow_instances where id = ?").param(id).query(String.class).single();
        long toUndo = jdbc.sql("select count(*) from compensations where instance_id = ? and status = 'RECORDED'")
                .param(id).query(Long.class).single();
        if (toUndo > 0) {
            jdbc.sql("""
                            update workflow_instances set compensating_for = ?, cancel_requested = false, status = 'PENDING',
                                   due_at = ?, lease_token = null, lease_owner = null, attempts = 0,
                                   last_error = coalesce(?, last_error), updated_at = ? where id = ?""")
                    .params(finalStatus, ts(now), truncate(error), ts(now), id).update();
            history(jdbc, id, step, "COMPENSATING", detail + "; undoing " + toUndo + " completed step"
                    + (toUndo == 1 ? "" : "s") + ", newest first", now);
        } else {
            jdbc.sql("""
                            update workflow_instances set status = ?, cancel_requested = false, due_at = null,
                                   lease_token = null, lease_owner = null, last_error = coalesce(?, last_error),
                                   completed_at = ?, updated_at = ? where id = ?""")
                    .params(finalStatus, truncate(error), ts(now), ts(now), id).update();
            history(jdbc, id, step, finalStatus, detail, now);
            ended(jdbc, id, finalStatus, now);
        }
    }

    /**
     * Call in the transaction that gives an instance its final status: counts it, and its
     * latency from the ledger event, once that transaction commits.
     */
    public void ended(JdbcClient jdbc, UUID id, String status, Instant now) {
        record Info(String tenant, String definition, OffsetDateTime occurredAt) {}
        Info info = jdbc.sql("""
                        select t.name as tenant, d.name as definition, e.occurred_at
                          from workflow_instances i
                          join tenants t on t.id = i.tenant_id
                          join workflow_definitions d on d.id = i.definition_id
                          join inbox_events e on e.event_id = i.event_id
                         where i.id = ?""")
                .param(id).query(Info.class).single();
        Duration sinceEvent = Duration.between(info.occurredAt().toInstant(), now);
        WorkflowMetrics.afterCommit(() -> metrics.ended(info.tenant(), info.definition(), status, sinceEvent));
    }

    /** The newest step still to undo, if any. */
    public Optional<Compensation> nextCompensation(Claimed c) {
        return DbScope.asTenant(c.tenantId(), () -> jdbc.sql("""
                        select id, step_id, action, transaction_id from compensations
                         where instance_id = ? and status = 'RECORDED' order by id desc limit 1""")
                .param(c.id()).query(Compensation.class).optional());
    }

    public static void recordCompensation(JdbcClient jdbc, UUID instanceId, String stepId, Outcome.Undo undo, Instant now) {
        jdbc.sql("""
                        insert into compensations (instance_id, step_id, action, transaction_id, status, created_at)
                        values (?, ?, ?, ?, 'RECORDED', ?) on conflict (instance_id, step_id) do nothing""")
                .params(instanceId, stepId, undo.action(), undo.transactionId(), ts(now)).update();
    }

    public static void history(JdbcClient jdbc, UUID instanceId, String stepId, String kind, String detail, Instant at) {
        jdbc.sql("insert into instance_history (instance_id, step_id, kind, detail, at) values (?, ?, ?, ?, ?)")
                .params(instanceId, stepId, kind, truncate(detail), ts(at)).update();
    }

    public static String truncate(String s) {
        return s == null || s.length() <= 1000 ? s : s.substring(0, 997) + "...";
    }
}
