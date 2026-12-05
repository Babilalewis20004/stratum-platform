package com.workflow.engine;

import com.workflow.definition.DefinitionJson;
import com.workflow.definition.WorkflowDefinition;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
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
 * a new token, and the stale worker's write is refused ({@link #checkpoint} returns false).
 * That is what makes "at most one worker's result counts" hold, even when two run at once.
 */
@Repository
public class InstanceRuntime {

    /** A claimed instance, with everything a step needs. */
    public record Claimed(UUID id, UUID tenantId, UUID leaseToken, String previousStatus, String currentStep,
                          Instant stepEnteredAt, int attempts, String definitionName, int definitionVersion,
                          WorkflowDefinition definition, UUID eventId, UUID aggregateId, JsonNode payload) {

        Claimed advancedTo(String step, Instant at) {
            return new Claimed(id, tenantId, leaseToken, previousStatus, step, at, 0, definitionName, definitionVersion,
                    definition, eventId, aggregateId, payload);
        }

        WorkflowDefinition.Step step() {
            return definition.steps().stream().filter(s -> s.id().equals(currentStep)).findFirst()
                    .orElseThrow(() -> new IllegalStateException("instance " + id + " is on unknown step " + currentStep));
        }
    }

    /** One locked transaction on a claimed instance; returns false if the lease was lost. */
    @FunctionalInterface
    public interface Checkpoint {
        void apply(JdbcClient jdbc);
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final DefinitionJson definitions;
    private final JsonMapper json;

    public InstanceRuntime(JdbcClient jdbc, TransactionTemplate tx, DefinitionJson definitions, JsonMapper json) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.definitions = definitions;
        this.json = json;
    }

    public static OffsetDateTime ts(Instant i) {
        return i == null ? null : i.atOffset(ZoneOffset.UTC);
    }

    /**
     * Claims up to {@code limit} due instances: PENDING or WAITING whose time has come, and
     * RUNNING whose lease expired (their worker died). SKIP LOCKED lets any number of workers on
     * any number of nodes claim concurrently without ever claiming the same instance.
     */
    public List<Claimed> claim(Instant now, int limit, String owner, Instant leaseUntil) {
        return tx.execute(status -> {
            record Row(UUID id, String previousStatus, String previousOwner) {}
            List<Row> rows = jdbc.sql("""
                            update workflow_instances w
                               set status = 'RUNNING', lease_token = gen_random_uuid(), lease_owner = ?, due_at = ?, updated_at = ?
                              from (select id, status as previous_status, lease_owner as previous_owner
                                      from workflow_instances
                                     where status in ('PENDING', 'WAITING', 'RUNNING') and due_at <= ?
                                     order by due_at
                                     limit ?
                                       for update skip locked) c
                             where w.id = c.id
                            returning w.id, c.previous_status, c.previous_owner""")
                    .params(owner, ts(leaseUntil), ts(now), ts(now), limit)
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
                }
            }
            java.util.Map<UUID, String> previous = new java.util.HashMap<>();
            rows.forEach(r -> previous.put(r.id(), r.previousStatus()));
            return jdbc.sql("""
                            select i.id, i.tenant_id, i.lease_token, i.current_step, i.step_entered_at, i.attempts,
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
                json.readTree(rs.getString("payload")));
    }

    /**
     * Runs {@code change} in a transaction holding the instance's row lock, if this worker still
     * holds the lease. Returns false, changing nothing, if it doesn't.
     */
    public boolean checkpoint(Claimed c, Checkpoint change) {
        Boolean ok = tx.execute(status -> {
            boolean held = jdbc.sql("select status = 'RUNNING' and lease_token = ? from workflow_instances where id = ? for update")
                    .params(c.leaseToken(), c.id()).query(Boolean.class).single();
            if (!held) {
                return false;
            }
            change.apply(jdbc);
            return true;
        });
        return Boolean.TRUE.equals(ok);
    }

    public static void history(JdbcClient jdbc, UUID instanceId, String stepId, String kind, String detail, Instant at) {
        jdbc.sql("insert into instance_history (instance_id, step_id, kind, detail, at) values (?, ?, ?, ?, ?)")
                .params(instanceId, stepId, kind, truncate(detail), ts(at)).update();
    }

    public static String truncate(String s) {
        return s == null || s.length() <= 1000 ? s : s.substring(0, 997) + "...";
    }
}
