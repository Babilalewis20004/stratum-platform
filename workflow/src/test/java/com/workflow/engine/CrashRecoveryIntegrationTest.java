package com.workflow.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.workflow.IntegrationTest;
import com.workflow.StubLedger;
import com.workflow.approval.ApprovalStore;
import com.workflow.definition.DefinitionJson;
import com.workflow.engine.InstanceRuntime.Claimed;
import com.workflow.ledger.LedgerClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * A worker process dies at the worst moments. "Dying" is an {@link Error} nothing catches: the
 * worker stops mid-flight, its lease stays in the database, and nothing after the crash point
 * runs. Another worker then takes over once the lease expires. In every case each effect on the
 * ledger happens once, and the timeline shows exactly what was done.
 */
class CrashRecoveryIntegrationTest extends IntegrationTest {

    static final class ProcessDied extends Error {
        ProcessDied(String where) {
            super("simulated crash " + where);
        }
    }

    static String moveThen(String last, UUID from, UUID via, UUID to) {
        return """
                {"name": "moves",
                 "trigger": {"event": "journal.transaction.posted"},
                 "steps": [
                   {"id": "first", "type": "ledger.transfer", "debit": {"value": "%s"}, "credit": {"value": "%s"},
                    "amount": {"value": 700}, "next": "second"},
                   {"id": "second", "type": "ledger.transfer", "debit": {"value": "%s"}, "credit": {"value": "%s"},
                    "amount": {"value": 700}, "next": "last"},
                   %s]}""".formatted(from, via, via, to, last);
    }

    @Autowired
    InstanceRuntime runtime;
    @Autowired
    Steps steps;
    @Autowired
    EngineProperties props;
    @Autowired
    ApprovalStore approvals;
    @Autowired
    LedgerClient ledgerClient;
    @Autowired
    JdbcClient appJdbcClient;
    @Autowired
    TransactionTemplate tx;
    @Autowired
    DefinitionJson definitions;
    @Autowired
    JsonMapper mapper;
    @Autowired
    Clock appClock;
    @Autowired
    com.workflow.metrics.WorkflowMetrics metrics;

    String tenant;
    String marker = "m-" + UUID.randomUUID();
    UUID a = UUID.randomUUID();
    UUID b = UUID.randomUUID();
    UUID c = UUID.randomUUID();
    Engine doomed;

    @BeforeEach
    void setUp() {
        engine.runDue();
        tenant = api().tenant("crash-" + UUID.randomUUID());
    }

    @AfterEach
    void stopDoomedEngine() {
        if (doomed != null) {
            doomed.destroy();
        }
    }

    @Test
    void diesAfterTheLedgerPostedATransferButBeforeTheCheckpoint() {
        UUID id = start("{\"id\": \"last\", \"type\": \"end\"}");
        doomed = new Engine(runtime, crashingSteps("second", false), props, clock);

        assertThatThrownBy(doomed::runDue).isInstanceOf(ProcessDied.class);
        // The ledger posted "second"; the engine never recorded it.
        assertThat(ledger.transfersFrom(b)).hasSize(1);
        assertThat(currentStep(id)).isEqualTo("second");
        assertThat(compensations(id)).containsExactly("first");
        assertThat(status(id)).isEqualTo("RUNNING");

        recoverAfterLeaseExpiry();

        assertThat(status(id)).isEqualTo("COMPLETED");
        List<StubLedger.Transfer> calls = ledger.transfersFrom(b);
        assertThat(calls).as("the step ran twice").hasSize(2);
        assertThat(calls).extracting(StubLedger.Transfer::idempotencyKey).containsOnly(key(id, "second"));
        assertThat(calls).extracting(StubLedger.Transfer::transactionId).as("but the ledger posted once")
                .containsOnly(calls.getFirst().transactionId());
        assertThat(compensations(id)).containsExactly("first", "second");
        assertThat(kinds(id)).containsExactly("STARTED", "STEP_COMPLETED", "RECOVERED", "STEP_COMPLETED", "COMPLETED");
    }

    @Test
    void diesInsideTheCheckpointTransactionSoNoneOfItIsWritten() {
        UUID id = start("{\"id\": \"last\", \"type\": \"end\"}");
        AtomicBoolean armed = new AtomicBoolean();
        InstanceRuntime dyingMidCommit = new InstanceRuntime(appJdbcClient, tx, definitions, mapper, appClock, metrics) {
            @Override
            public Checkpointed checkpoint(Claimed claimed, Checkpoint change) {
                return super.checkpoint(claimed, jdbc -> {
                    change.apply(jdbc); // the step's update, its compensation record and its history line...
                    if (claimed.currentStep().equals("second") && armed.compareAndSet(true, false)) {
                        throw new ProcessDied("before commit"); // ...all rolled back together
                    }
                });
            }
        };
        armed.set(true);
        doomed = new Engine(dyingMidCommit, steps, props, clock);

        assertThatThrownBy(doomed::runDue).isInstanceOf(ProcessDied.class);
        assertThat(currentStep(id)).isEqualTo("second");
        assertThat(compensations(id)).containsExactly("first");
        assertThat(kinds(id)).containsExactly("STARTED", "STEP_COMPLETED");

        recoverAfterLeaseExpiry();

        assertThat(status(id)).isEqualTo("COMPLETED");
        List<StubLedger.Transfer> calls = ledger.transfersFrom(b);
        assertThat(calls).as("the step ran again").hasSize(2);
        assertThat(calls).extracting(StubLedger.Transfer::transactionId).as("one posting").containsOnly(calls.getFirst().transactionId());
        assertThat(compensations(id)).containsExactly("first", "second");
        assertThat(kinds(id)).containsExactly("STARTED", "STEP_COMPLETED", "RECOVERED", "STEP_COMPLETED", "COMPLETED");
    }

    @Test
    void diesWhileUndoingAndEveryStepIsStillUndoneExactlyOnce() {
        UUID id = start("{\"id\": \"last\", \"type\": \"fail\", \"reason\": \"stop here\"}");
        doomed = new Engine(runtime, crashingSteps("second", true), props, clock);

        assertThatThrownBy(doomed::runDue).isInstanceOf(ProcessDied.class);
        UUID secondTx = ledger.transfersFrom(b).getFirst().transactionId();
        UUID firstTx = ledger.transfersFrom(a).getFirst().transactionId();
        assertThat(ledger.reversalsOf(secondTx)).as("the ledger reversed it; the engine never recorded that").hasSize(1);
        assertThat(status(id)).isEqualTo("COMPENSATING");

        recoverAfterLeaseExpiry();

        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(ledger.reversalsOf(secondTx)).hasSize(2)
                .extracting(StubLedger.Call::idempotencyKey).containsOnly(key(id, "second:compensate"));
        assertThat(ledger.reversalsOf(firstTx)).hasSize(1);
        assertThat(kinds(id)).containsExactly("STARTED", "STEP_COMPLETED", "STEP_COMPLETED", "COMPENSATING", "RECOVERED",
                "UNDONE", "UNDONE", "COMPENSATED", "FAILED");
    }

    /** Steps that do their work, then the process dies before the engine hears the result. */
    Steps crashingSteps(String step, boolean whileCompensating) {
        AtomicBoolean armed = new AtomicBoolean(true);
        return new Steps(approvals, ledgerClient) {
            @Override
            public Outcome run(Claimed claimed, Instant now) {
                Outcome o = super.run(claimed, now);
                if (!whileCompensating && claimed.currentStep().equals(step) && armed.compareAndSet(true, false)) {
                    throw new ProcessDied("after step " + step);
                }
                return o;
            }

            @Override
            public Outcome.Compensated compensate(Claimed claimed, String stepId, String action, UUID transactionId) {
                Outcome.Compensated o = super.compensate(claimed, stepId, action, transactionId);
                if (whileCompensating && stepId.equals(step) && armed.compareAndSet(true, false)) {
                    throw new ProcessDied("after undoing " + step);
                }
                return o;
            }
        };
    }

    UUID start(String lastStep) {
        upload(tenant, scoped(moveThen(lastStep, a, b, c), marker));
        return instanceOf(tenant, post(UUID.randomUUID(), 0, "GBP", marker));
    }

    void recoverAfterLeaseExpiry() {
        clock.advance(props.lease().plus(Duration.ofSeconds(1)));
        engine.runDue();
    }

    String status(UUID id) {
        return api().get("/api/v1/instances/" + id, tenant).body().get("status").asString();
    }

    String currentStep(UUID id) {
        return jdbc.sql("select current_step from workflow_instances where id = ?").param(id).query(String.class).single();
    }

    List<String> compensations(UUID id) {
        return jdbc.sql("select step_id from compensations where instance_id = ? order by id").param(id).query(String.class).list();
    }

    List<String> kinds(UUID id) {
        return jdbc.sql("select kind from instance_history where instance_id = ? order by id").param(id).query(String.class).list();
    }

    static String key(UUID instance, String name) {
        return UUID.nameUUIDFromBytes((instance + ":" + name).getBytes(StandardCharsets.UTF_8)).toString();
    }
}
