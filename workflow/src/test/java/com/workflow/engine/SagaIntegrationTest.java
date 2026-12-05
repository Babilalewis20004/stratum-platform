package com.workflow.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.workflow.Api;
import com.workflow.IntegrationTest;
import com.workflow.StubLedger.Reply;
import com.workflow.db.DbScope;
import com.workflow.engine.InstanceRuntime.Claimed;
import com.workflow.event.LedgerEvent;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * Sagas: steps that moved money are undone, newest first, when the workflow fails or is
 * cancelled. Each undo is a ledger reversal with its own stable idempotency key.
 */
class SagaIntegrationTest extends IntegrationTest {

    /** Hold the money in suspense while a person reviews; release it or give it back. */
    static String holdAndReview(UUID customer, UUID suspense, UUID payee) {
        return """
                {"name": "hold-and-review",
                 "trigger": {"event": "journal.transaction.posted"},
                 "steps": [
                   {"id": "hold", "type": "ledger.transfer", "debit": {"value": "%1$s"}, "credit": {"value": "%2$s"},
                    "amount": {"value": 5000}, "next": "review"},
                   {"id": "review", "type": "approval", "on": {"approved": "release", "rejected": "refuse"}},
                   {"id": "release", "type": "ledger.transfer", "debit": {"value": "%2$s"}, "credit": {"value": "%3$s"},
                    "amount": {"value": 5000}, "next": "done"},
                   {"id": "refuse", "type": "fail", "reason": "rejected in review"},
                   {"id": "done", "type": "end"}]}""".formatted(customer, suspense, payee);
    }

    @Autowired
    InstanceRuntime runtime;
    @Autowired
    EngineProperties props;

    Api api;
    String tenant;
    String marker = "m-" + UUID.randomUUID();
    UUID customer = UUID.randomUUID();
    UUID suspense = UUID.randomUUID();
    UUID payee = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        engine.runDue();
        api = api();
        tenant = api.tenant("saga-" + UUID.randomUUID());
        upload(tenant, scoped(holdAndReview(customer, suspense, payee), marker));
    }

    /** Started and run until it waits for review, with the money on hold. */
    UUID heldForReview() {
        UUID id = instanceOf(tenant, post(UUID.randomUUID(), 0, "GBP", marker));
        engine.runDue();
        assertThat(status(id)).isEqualTo("WAITING");
        assertThat(ledger.transfersFrom(customer)).hasSize(1);
        return id;
    }

    UUID holdTransaction() {
        return ledger.transfersFrom(customer).getLast().transactionId();
    }

    @Test
    void approvedMovesTheMoneyOnAndUndoesNothing() {
        UUID id = heldForReview();
        decide(id, "approve");
        engine.runDue();

        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(ledger.transfersFrom(suspense)).singleElement()
                .satisfies(t -> assertThat(t.body()).contains("\"creditAccountId\":\"" + payee + "\"", "\"amountMinorUnits\":5000",
                        "\"currency\":\"GBP\"")); // the event's currency
        assertThat(ledger.reversalsOf(holdTransaction())).isEmpty();
    }

    @Test
    void rejectedFailsAfterGivingTheHeldMoneyBack() {
        UUID id = heldForReview();
        decide(id, "reject");
        engine.runDue();

        JsonNode i = instance(id);
        assertThat(i.get("status").asString()).isEqualTo("FAILED");
        assertThat(i.get("lastError").asString()).isEqualTo("rejected in review");
        assertThat(ledger.reversalsOf(holdTransaction())).singleElement()
                .satisfies(call -> assertThat(call.idempotencyKey()).isEqualTo(key(id, "hold:compensate")));
        assertThat(kinds(id)).containsExactly("STARTED", "STEP_COMPLETED", "WAITING", "APPROVAL_DECIDED", "STEP_COMPLETED",
                "COMPENSATING", "UNDONE", "COMPENSATED", "FAILED");
        assertThat(ledger.transfersFrom(suspense)).as("never released").isEmpty();
    }

    @Test
    void everyCompletedStepIsUndoneNewestFirst() {
        String marker2 = "m-" + UUID.randomUUID();
        upload(tenant, scoped("""
                {"name": "two-moves",
                 "trigger": {"event": "journal.transaction.posted"},
                 "steps": [
                   {"id": "first", "type": "ledger.transfer", "debit": {"value": "%1$s"}, "credit": {"value": "%2$s"},
                    "amount": {"value": 100}, "next": "second"},
                   {"id": "second", "type": "ledger.transfer", "debit": {"value": "%2$s"}, "credit": {"value": "%3$s"},
                    "amount": {"value": 100}, "next": "stop"},
                   {"id": "stop", "type": "fail", "reason": "changed my mind"}]}""".formatted(customer, suspense, payee), marker2));
        UUID id = instanceOf(tenant, post(UUID.randomUUID(), 0, "GBP", marker2));
        engine.runDue();

        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(history(id)).filteredOn(h -> h.get("kind").asString().equals("UNDONE"))
                .extracting(h -> h.get("stepId").asString()).containsExactly("second", "first");
        assertThat(ledger.reversalsOf(ledger.transfersFrom(customer).getLast().transactionId())).hasSize(1);
        assertThat(ledger.reversalsOf(ledger.transfersFrom(suspense).getLast().transactionId())).hasSize(1);
    }

    @Test
    void aRefusedTransferFailsAtOnceWithNothingToUndo() {
        ledger.scriptTransfers(customer, new Reply(422, "{\"detail\": \"insufficient funds\"}", Map.of()));
        UUID id = instanceOf(tenant, post(UUID.randomUUID(), 0, "GBP", marker));
        engine.runDue();

        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(instance(id).get("lastError").asString()).isEqualTo("ledger refused the transfer (422): insufficient funds");
        assertThat(kinds(id)).containsExactly("STARTED", "FAILED");
    }

    @Test
    void aCompensationIsRetriedUntilTheLedgerIsBack() {
        UUID id = heldForReview();
        ledger.script(holdTransaction(), Reply.of(503), Reply.of(503));
        decide(id, "reject");
        clock.freeze(); // so the 1 s backoff can't run out while a slow machine is still in runDue
        try {
            engine.runDue();

            JsonNode i = instance(id);
            assertThat(i.get("status").asString()).isEqualTo("COMPENSATING");
            assertThat(i.get("attempts").asInt()).isEqualTo(1);
            assertThat(i.get("lastError").asString()).as("still the reason it is stopping").isEqualTo("rejected in review");

            for (int n = 0; n < 2; n++) {
                clock.advance(Duration.ofMinutes(10));
                engine.runDue();
            }
        } finally {
            clock.unfreeze();
        }
        assertThat(status(id)).isEqualTo("FAILED");
        assertThat(ledger.reversalsOf(holdTransaction())).hasSize(3)
                .extracting(c -> c.idempotencyKey()).containsOnly(key(id, "hold:compensate"));
    }

    @Test
    void aCompensationTheLedgerRefusesIsLeftForAnOperator() {
        UUID id = heldForReview();
        ledger.script(holdTransaction(), new Reply(422, "{\"detail\": \"account closed\"}", Map.of()));
        decide(id, "reject");
        engine.runDue();

        JsonNode i = instance(id);
        assertThat(i.get("status").asString()).isEqualTo("FAILED");
        assertThat(i.get("lastError").asString()).startsWith("compensation failed: ledger refused to reverse")
                .contains("account closed", "1 step not undone: needs an operator");
        assertThat(kinds(id)).endsWith("COMPENSATING", "COMPENSATION_FAILED");
    }

    @Test
    void cancellingAWaitingInstanceGivesTheHeldMoneyBack() {
        UUID id = heldForReview();

        Api.Response cancelled = cancel(id);
        assertThat(cancelled.status()).isEqualTo(200);
        assertThat(cancelled.body().get("status").asString()).isEqualTo("COMPENSATING");
        engine.runDue();

        assertThat(status(id)).isEqualTo("CANCELLED");
        assertThat(ledger.reversalsOf(holdTransaction())).hasSize(1);
        assertThat(api.get("/api/v1/approvals?status=CANCELLED", tenant).body())
                .anyMatch(a -> a.get("instanceId").asString().equals(id.toString()));
        assertThat(cancel(id).status()).isEqualTo(409);
    }

    @Test
    void aCancelArrivingMidStepWaitsForTheStepSoItsTransferIsUndoneToo() {
        UUID id = instanceOf(tenant, post(UUID.randomUUID(), 0, "GBP", marker));
        Instant now = clock.instant();
        List<Claimed> claimed = runtime.claim(now, 20, "busy-worker", now.plus(props.lease()));
        Claimed mine = claimed.stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow();

        // The worker holds it (about to post the transfer) when the cancel arrives.
        Api.Response requested = cancel(id);
        assertThat(requested.status()).isEqualTo(202);
        assertThat(requested.body().get("status").asString()).isEqualTo("RUNNING");
        assertThat(requested.body().get("cancelRequested").asBoolean()).isTrue();
        assertThat(cancel(id).status()).as("asking twice is harmless").isEqualTo(202);

        claimed.forEach(engine::run); // the step runs, posts the transfer, and stops at its checkpoint
        assertThat(ledger.transfersFrom(customer)).hasSize(1);
        assertThat(status(id)).isEqualTo("COMPENSATING");
        engine.runDue();

        assertThat(status(id)).isEqualTo("CANCELLED");
        assertThat(ledger.reversalsOf(holdTransaction())).hasSize(1);
        assertThat(kinds(id)).containsExactly("STARTED", "CANCEL_REQUESTED", "STEP_COMPLETED", "COMPENSATING", "UNDONE",
                "COMPENSATED", "CANCELLED");
        assertThat(ledger.transfersFrom(customer)).as("the review step never ran").hasSize(1);
        assertThat(mine.cancelRequested()).isFalse(); // it was claimed before the request
    }

    @Test
    void transferValuesCanComeFromTheEvent() {
        String marker2 = "m-" + UUID.randomUUID();
        upload(tenant, scoped("""
                {"name": "sweep",
                 "trigger": {"event": "journal.transaction.posted"},
                 "steps": [
                   {"id": "sweep", "type": "ledger.transfer", "debit": {"path": "/entries/1/accountId"},
                    "credit": {"value": "%s"}, "amount": {"path": "/entries/1/amountMinorUnits"}, "next": "done"},
                   {"id": "done", "type": "end"}]}""".formatted(suspense), marker2));
        UUID payer = UUID.randomUUID();
        UUID event = UUID.randomUUID();
        String payload = """
                {"id": "%s", "currency": "USD", "description": "%s",
                 "entries": [{"accountId": "%s", "direction": "DEBIT", "amountMinorUnits": 0},
                             {"accountId": "%s", "direction": "CREDIT", "amountMinorUnits": 12345}]}"""
                .formatted(UUID.randomUUID(), marker2, UUID.randomUUID(), payer);
        DbScope.asSystem(() -> intake.accept(new LedgerEvent(event, "journal.transaction.posted", "JournalTransaction",
                UUID.randomUUID(), Instant.now(), json.readTree(payload)), "test", 0, 0));
        UUID id = instanceOf(tenant, event);
        engine.runDue();

        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(ledger.transfersFrom(payer)).singleElement().satisfies(t -> assertThat(t.body())
                .contains("\"amountMinorUnits\":12345", "\"currency\":\"USD\"", "\"creditAccountId\":\"" + suspense + "\""));
    }

    @Test
    void transferAndFailStepsAreValidated() {
        Api.Response r = api.post("/api/v1/definitions", """
                {"name": "bad-saga",
                 "trigger": {"event": "journal.transaction.posted"},
                 "steps": [
                   {"id": "move", "type": "ledger.transfer", "credit": {"value": "not-a-uuid"},
                    "amount": {"value": -5}, "currency": {"value": "GBP", "path": "/currency"}, "next": "stop"},
                   {"id": "stop", "type": "fail"}]}""", tenant);
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body().get("errors")).extracting(e -> e.get("path").asString() + ": " + e.get("message").asString())
                .contains("steps[0].debit: is required: {\"value\": ...} or {\"path\": \"/...\"}",
                        "steps[0].credit.value: must be an account id",
                        "steps[0].amount.value: must be a positive whole number of minor units",
                        "steps[0].currency: needs exactly one of value or path",
                        "steps[1].reason: is required, at most 500 characters");
    }

    void decide(UUID instance, String decision) {
        for (JsonNode a : api.get("/api/v1/approvals?status=PENDING", tenant).body()) {
            if (a.get("instanceId").asString().equals(instance.toString())) {
                Api.Response r = api.post("/api/v1/approvals/" + a.get("id").asString() + "/decision",
                        "{\"decision\": \"" + decision + "\", \"decidedBy\": \"ana\"}", tenant);
                assertThat(r.status()).as(r.raw().body()).isEqualTo(200);
                return;
            }
        }
        throw new AssertionError("no pending approval for " + instance);
    }

    Api.Response cancel(UUID id) {
        return api.send("POST", "/api/v1/instances/" + id + "/cancel", null, "Authorization", "Bearer " + tenant);
    }

    JsonNode instance(UUID id) {
        return api.get("/api/v1/instances/" + id, tenant).body();
    }

    String status(UUID id) {
        return instance(id).get("status").asString();
    }

    List<JsonNode> history(UUID id) {
        List<JsonNode> out = new ArrayList<>();
        api.get("/api/v1/instances/" + id + "/history", tenant).body().forEach(out::add);
        return out;
    }

    List<String> kinds(UUID id) {
        return history(id).stream().map(h -> h.get("kind").asString()).toList();
    }

    static String key(UUID instance, String name) {
        return UUID.nameUUIDFromBytes((instance + ":" + name).getBytes(StandardCharsets.UTF_8)).toString();
    }
}
