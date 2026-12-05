package com.workflow.event;

import com.workflow.definition.Condition;
import com.workflow.definition.DefinitionStore;
import com.workflow.definition.StoredDefinition;
import com.workflow.engine.InstanceRuntime;
import com.workflow.metrics.WorkflowMetrics;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.workflow.engine.InstanceRuntime.ts;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns one ledger event into workflow instances, exactly once.
 *
 * <p>Kafka delivers at least once: after a crash or a rebalance, records whose offsets were not
 * yet committed are read again. So in one database transaction this:
 * <ol>
 *   <li>inserts the event into the inbox, keyed by its ledger event ID. If it is already there,
 *       this is a redelivery: nothing else happens;</li>
 *   <li>starts an instance of every tenant definition the event triggers.</li>
 * </ol>
 * The listener commits the offset only after this commits. A crash in between means a
 * redelivery that step 1 absorbs; the inbox and the instances can never disagree.
 */
@Service
public class EventIntake {

    public record Result(boolean duplicate, int instancesStarted) {}

    private static final Logger log = LoggerFactory.getLogger(EventIntake.class);

    private final JdbcClient jdbc;
    private final DefinitionStore definitions;
    private final JsonMapper json;
    private final Clock clock;
    private final WorkflowMetrics metrics;
    private final com.workflow.engine.WorkSignal signal;

    public EventIntake(JdbcClient jdbc, DefinitionStore definitions, JsonMapper json, Clock clock, WorkflowMetrics metrics,
            com.workflow.engine.WorkSignal signal) {
        this.signal = signal;
        this.jdbc = jdbc;
        this.definitions = definitions;
        this.json = json;
        this.clock = clock;
        this.metrics = metrics;
    }

    @Transactional
    public Result accept(LedgerEvent e, String topic, int partition, long offset) {
        int inserted = jdbc.sql("""
                        insert into inbox_events (event_id, event_type, aggregate_type, aggregate_id, occurred_at, payload,
                                                  topic, kafka_partition, kafka_offset, instances_started)
                        values (?, ?, ?, ?, ?, cast(? as jsonb), ?, ?, ?, 0)
                        on conflict (event_id) do nothing""")
                .params(e.eventId(), e.eventType(), e.aggregateType(), e.aggregateId(),
                        java.sql.Timestamp.from(e.occurredAt()), json.writeValueAsString(e.payload()),
                        topic, partition, offset)
                .update();
        if (inserted == 0) {
            log.info("Duplicate delivery of event {} ({}) at {}-{}@{}: already processed", e.eventId(), e.eventType(),
                    topic, partition, offset);
            WorkflowMetrics.afterCommit(() -> metrics.event(true, java.time.Duration.ZERO));
            return new Result(true, 0);
        }

        int started = 0;
        for (StoredDefinition d : definitions.triggeredBy(e.eventType())) {
            if (!matches(d, e)) {
                continue;
            }
            UUID instanceId = UUID.randomUUID();
            String firstStep = d.definition().steps().getFirst().id();
            Instant now = clock.instant();
            int created = jdbc.sql("""
                            insert into workflow_instances (id, tenant_id, definition_id, event_id, status, current_step,
                                                            due_at, step_entered_at, created_at, updated_at)
                            values (?, ?, ?, ?, 'PENDING', ?, ?, ?, ?, ?)
                            on conflict (definition_id, event_id) do nothing""")
                    .params(instanceId, d.tenantId(), d.id(), e.eventId(), firstStep, ts(now), ts(now), ts(now), ts(now))
                    .update();
            if (created == 1) {
                String tenantName = jdbc.sql("select name from tenants where id = ?").param(d.tenantId()).query(String.class).single();
                WorkflowMetrics.afterCommit(() -> metrics.started(tenantName, d.name()));
                InstanceRuntime.history(jdbc, instanceId, firstStep, "STARTED",
                        "started by " + e.eventType() + " " + e.eventId() + " (" + d.name() + " v" + d.version() + ")", now);
            }
            started += created;
            log.info("Event {} ({}) started workflow {} v{} for tenant {}", e.eventId(), e.eventType(), d.name(),
                    d.version(), d.tenantId());
        }
        jdbc.sql("update inbox_events set instances_started = ? where event_id = ?").params(started, e.eventId()).update();
        java.time.Duration lag = java.time.Duration.between(e.occurredAt(), Instant.now());
        WorkflowMetrics.afterCommit(() -> metrics.event(false, lag));
        if (started > 0) {
            signal.signalAfterCommit(); // claim the new instances now, not at the next tick
        }
        return new Result(false, started);
    }

    private static boolean matches(StoredDefinition d, LedgerEvent e) {
        List<Condition> when = d.definition().trigger().when();
        return when == null || when.stream().allMatch(c -> c.test(e.payload()));
    }
}
