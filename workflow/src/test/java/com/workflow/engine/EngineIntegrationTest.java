package com.workflow.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.workflow.Api;
import com.workflow.IntegrationTest;
import com.workflow.StubLedger.Reply;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Workflows running end to end: approvals, timeouts, the ledger reversal and its retries, timers, branches, cancel. */
class EngineIntegrationTest extends IntegrationTest {

    static final String REVIEW = """
            {"name": "review",
             "trigger": {"event": "journal.transaction.posted"},
             "steps": [
               {"id": "review", "type": "approval", "assignee": "risk", "timeout": "P1D",
                "on": {"approved": "done", "rejected": "reverse", "timeout": "reverse"}},
               {"id": "reverse", "type": "ledger.reverse", "next": "reversed"},
               {"id": "done", "type": "end"},
               {"id": "reversed", "type": "end"}]}""";

    Api api;
    String tenant;
    /** This test's events and definitions find each other by it, and nobody else's. */
    String marker = "m-" + UUID.randomUUID();

    @BeforeEach
    void setUp() {
        engine.runDue(); // leave nothing due from earlier tests
        api = api();
        tenant = api.tenant("t-" + UUID.randomUUID());
    }

    void define(String definition) {
        upload(tenant, scoped(definition, marker));
    }

    /**
     * Amount 0: other test classes leave definitions behind (sharing this database) that fire on
     * any amount of at least 1; at 0 only this test's own marked definitions start.
     */
    UUID start(UUID tx, String currency) {
        return instanceOf(tenant, post(tx, 0, currency, marker));
    }

    @Nested
    class Approvals {

        UUID tx = UUID.randomUUID();
        UUID instance;

        @BeforeEach
        void startAndReachTheApproval() {
            define(REVIEW);
            instance = start(tx, "GBP");
            engine.runDue();
        }

        @Test
        void waitsForADecisionWithATaskInTheInbox() {
            JsonNode i = instance();
            assertThat(i.get("status").asString()).isEqualTo("WAITING");
            assertThat(i.get("currentStep").asString()).isEqualTo("review");

            JsonNode task = pendingTask();
            assertThat(task.get("assignee").asString()).isEqualTo("risk");
            assertThat(task.get("instanceId").asString()).isEqualTo(instance.toString());
            assertThat(Instant.parse(task.get("dueAt").asString()))
                    .isEqualTo(Instant.parse(i.get("dueAt").asString())) // the instance wakes at the timeout
                    .isAfter(clock.instant().plus(Duration.ofHours(23)));
        }

        @Test
        void approvedFinishesWithoutTouchingTheLedger() {
            decide("approve", "ana").assertStatus(200);
            engine.runDue();

            assertThat(instance().get("status").asString()).isEqualTo("COMPLETED");
            assertThat(instance().get("currentStep").asString()).isEqualTo("done");
            assertThat(ledger.reversalsOf(tx)).isEmpty();
            assertThat(kinds()).containsExactly("STARTED", "WAITING", "APPROVAL_DECIDED", "STEP_COMPLETED", "COMPLETED");
            assertThat(history().get(3).get("detail").asString()).isEqualTo("approved by ana -> done");
        }

        @Test
        void rejectedReversesTheTransactionOnceWithAStableIdempotencyKey() {
            decide("reject", "ben").assertStatus(200);
            engine.runDue();

            assertThat(instance().get("status").asString()).isEqualTo("COMPLETED");
            assertThat(instance().get("currentStep").asString()).isEqualTo("reversed");
            assertThat(ledger.reversalsOf(tx)).singleElement().satisfies(call -> {
                assertThat(call.authorization()).isEqualTo("Bearer stub-token");
                assertThat(call.idempotencyKey()).isEqualTo(expectedKey());
                assertThat(call.body()).contains("\"referenceCode\":\"WF-").contains("Reversed by workflow review v1");
            });
            assertThat(history()).extracting(h -> h.get("detail").asString())
                    .anyMatch(d -> d.startsWith("reversed: ledger transaction "));
        }

        @Test
        void noDecisionBeforeTheTimeoutTakesTheTimeoutPath() {
            clock.advance(Duration.ofDays(1).plusSeconds(1));
            engine.runDue();

            assertThat(instance().get("status").asString()).isEqualTo("COMPLETED");
            assertThat(ledger.reversalsOf(tx)).singleElement()
                    .satisfies(call -> assertThat(call.idempotencyKey()).isEqualTo(expectedKey()));
            assertThat(api.get("/api/v1/approvals?status=EXPIRED", tenant).body())
                    .anyMatch(a -> a.get("instanceId").asString().equals(instance.toString()));
            decide("approve", "late").assertStatus(409);
        }

        @Test
        void aDecisionCountsOnceAndOnlyInItsOwnTenant() {
            String other = api.tenant("o-" + UUID.randomUUID());
            String id = pendingTask().get("id").asString();

            assertThat(api.post("/api/v1/approvals/" + id + "/decision", body("approve", "mallory"), other).status())
                    .isEqualTo(404);
            decide("approve", "ana").assertStatus(200);
            Api.Response twice = api.post("/api/v1/approvals/" + id + "/decision", body("reject", "ben"), tenant);
            assertThat(twice.status()).isEqualTo(409);
            assertThat(twice.body().get("detail").asString()).contains("already APPROVED");
            assertThat(api.post("/api/v1/approvals/" + id + "/decision", body("maybe", "x"), tenant).status())
                    .isEqualTo(400);
        }

        @Test
        void cancellingStopsItAndClosesItsTask() {
            assertThat(api.send("POST", "/api/v1/instances/" + instance + "/cancel",
                    "{\"reason\": \"duplicate\"}", "Authorization", "Bearer " + tenant).status()).isEqualTo(200);

            assertThat(instance().get("status").asString()).isEqualTo("CANCELLED");
            assertThat(kinds()).last().isEqualTo("CANCELLED");
            decide("approve", "ana").assertStatus(409);
            assertThat(api.send("POST", "/api/v1/instances/" + instance + "/cancel", null,
                    "Authorization", "Bearer " + tenant).status()).isEqualTo(409);
            engine.runDue();
            assertThat(instance().get("status").asString()).isEqualTo("CANCELLED");
        }

        JsonNode pendingTask() {
            for (JsonNode a : api.get("/api/v1/approvals?status=PENDING", tenant).body()) {
                if (a.get("instanceId").asString().equals(instance.toString())) {
                    return a;
                }
            }
            throw new AssertionError("no pending approval for " + instance);
        }

        Decided decide(String decision, String by) {
            return new Decided(api.post("/api/v1/approvals/" + pendingOrAny() + "/decision", body(decision, by), tenant));
        }

        String pendingOrAny() {
            JsonNode all = api.get("/api/v1/approvals?limit=200", tenant).body();
            for (JsonNode a : all) {
                if (a.get("instanceId").asString().equals(instance.toString())) {
                    return a.get("id").asString();
                }
            }
            throw new AssertionError("no approval for " + instance);
        }

        String expectedKey() {
            return UUID.nameUUIDFromBytes((instance + ":reverse").getBytes(StandardCharsets.UTF_8)).toString();
        }

        JsonNode instance() {
            return api.get("/api/v1/instances/" + instance, tenant).body();
        }

        List<String> kinds() {
            return history().stream().map(h -> h.get("kind").asString()).toList();
        }

        List<JsonNode> history() {
            List<JsonNode> out = new java.util.ArrayList<>();
            api.get("/api/v1/instances/" + instance + "/history", tenant).body().forEach(out::add);
            return out;
        }
    }

    @Nested
    class LedgerFailures {

        static final String REVERSE_AT_ONCE = """
                {"name": "auto-reverse",
                 "trigger": {"event": "journal.transaction.posted"},
                 "steps": [{"id": "reverse", "type": "ledger.reverse", "next": "done"}, {"id": "done", "type": "end"}]}""";

        UUID tx = UUID.randomUUID();

        @BeforeEach
        void definition() {
            define(REVERSE_AT_ONCE);
            clock.freeze(); // these tests measure backoff delays exactly
        }

        @AfterEach
        void thaw() {
            clock.unfreeze();
        }

        @Test
        void retriesWithExponentialBackoffUsingTheSameKeyThenSucceeds() {
            ledger.script(tx, Reply.of(503), Reply.of(503));
            UUID instance = start();

            engine.runDue();
            JsonNode afterFirst = instance(instance);
            assertThat(afterFirst.get("status").asString()).isEqualTo("PENDING");
            assertThat(afterFirst.get("attempts").asInt()).isEqualTo(1);
            assertThat(afterFirst.get("lastError").asString()).contains("503");
            assertThat(Duration.between(clock.instant(), Instant.parse(afterFirst.get("dueAt").asString())))
                    .isEqualTo(Duration.ofSeconds(1));

            assertThat(engine.runDue()).as("not due yet").isZero();
            clock.advance(Duration.ofSeconds(1));
            engine.runDue();
            assertThat(instance(instance).get("attempts").asInt()).isEqualTo(2);
            clock.advance(Duration.ofSeconds(2)); // doubled
            engine.runDue();

            assertThat(instance(instance).get("status").asString()).isEqualTo("COMPLETED");
            assertThat(ledger.reversalsOf(tx)).hasSize(3)
                    .extracting(c -> c.idempotencyKey()).containsOnly(ledger.reversalsOf(tx).getFirst().idempotencyKey());
        }

        @Test
        void honoursRetryAfterFromAnOverloadedLedger() {
            ledger.script(tx, new Reply(429, "{\"detail\": \"slow down\"}", Map.of("Retry-After", "30")));
            UUID instance = start();

            engine.runDue();

            assertThat(Duration.between(clock.instant(), Instant.parse(instance(instance).get("dueAt").asString())))
                    .isEqualTo(Duration.ofSeconds(30));
        }

        @Test
        void givesUpAfterMaxAttempts() {
            ledger.script(tx, Reply.of(503), Reply.of(503), Reply.of(503), Reply.of(503), Reply.of(503), Reply.of(503));
            UUID instance = start();

            for (int i = 0; i < 8; i++) {
                engine.runDue();
                clock.advance(Duration.ofMinutes(10));
            }

            JsonNode i = instance(instance);
            assertThat(i.get("status").asString()).isEqualTo("FAILED");
            assertThat(i.get("lastError").asString()).startsWith("gave up after 6 attempts");
            assertThat(ledger.reversalsOf(tx)).hasSize(6);
        }

        @Test
        void aRefusalFailsAtOnceWithTheLedgersReason() {
            ledger.script(tx, new Reply(422, "{\"detail\": \"insufficient funds in account X\"}", Map.of()));
            UUID instance = start();

            engine.runDue();

            JsonNode i = instance(instance);
            assertThat(i.get("status").asString()).isEqualTo("FAILED");
            assertThat(i.get("lastError").asString()).isEqualTo("ledger refused the reversal (422): insufficient funds in account X");
            assertThat(ledger.reversalsOf(tx)).hasSize(1);
        }

        @Test
        void aTransactionSomeoneElseAlreadyReversedCountsAsDone() {
            ledger.script(tx, Reply.of(409));
            ledger.status(tx, "REVERSED");
            UUID instance = start();

            engine.runDue();

            assertThat(instance(instance).get("status").asString()).isEqualTo("COMPLETED");
        }

        @Test
        void a409ForATransactionThatIsNotReversedIsARefusal() {
            ledger.script(tx, Reply.of(409)); // e.g. it is itself a reversal
            UUID instance = start();

            engine.runDue();

            assertThat(instance(instance).get("status").asString()).isEqualTo("FAILED");
        }

        UUID start() {
            return EngineIntegrationTest.this.start(tx, "GBP");
        }
    }

    @Nested
    class TimersAndBranches {

        @Test
        void branchesOnThePayloadAndSleepsUntilTheTimer() {
            define("""
                    {"name": "cool-off",
                     "trigger": {"event": "journal.transaction.posted"},
                     "steps": [
                       {"id": "route", "type": "branch",
                        "cases": [{"when": [{"path": "/currency", "op": "eq", "value": "GBP"}], "next": "cool"}],
                        "otherwise": "done"},
                       {"id": "cool", "type": "wait", "duration": "PT1H", "next": "done"},
                       {"id": "done", "type": "end"}]}""");
            UUID gbp = start(UUID.randomUUID(), "GBP");
            UUID usd = start(UUID.randomUUID(), "USD");

            engine.runDue();

            assertThat(instance(usd).get("status").asString()).isEqualTo("COMPLETED");
            JsonNode sleeping = instance(gbp);
            assertThat(sleeping.get("status").asString()).isEqualTo("PENDING");
            assertThat(sleeping.get("currentStep").asString()).isEqualTo("cool");
            clock.advance(Duration.ofMinutes(59));
            engine.runDue();
            assertThat(instance(gbp).get("status").asString()).isEqualTo("PENDING");

            clock.advance(Duration.ofMinutes(2));
            engine.runDue();
            assertThat(instance(gbp).get("status").asString()).isEqualTo("COMPLETED");
        }
    }

    JsonNode instance(UUID id) {
        return api.get("/api/v1/instances/" + id, tenant).body();
    }

    static String body(String decision, String by) {
        return "{\"decision\": \"" + decision + "\", \"decidedBy\": \"" + by + "\"}";
    }

    record Decided(Api.Response response) {
        void assertStatus(int status) {
            assertThat(response.status()).as(response.raw().body()).isEqualTo(status);
        }
    }
}
