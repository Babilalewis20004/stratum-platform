package com.labelling.payout;

import static org.assertj.core.api.Assertions.assertThat;

import com.labelling.Api;
import com.labelling.IntegrationTest;
import com.labelling.StubLedger;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/** Paying labellers through the ledger: once per annotation, however often a payout is sent. */
class PayoutIntegrationTest extends IntegrationTest {

    static final String A = "{\"label\": \"a\"}";

    @Autowired
    PayoutService payouts;
    @Autowired
    PlatformTransactionManager transactions;

    /** Each test has its own funding account, so the stub's record of it is the test's own. */
    UUID funding;

    @BeforeEach
    void fundingAccount() {
        funding = UUID.randomUUID();
    }

    /** Pays 25p per annotation from this test's funding account; {@code minGoldAccuracy} may be null. */
    UUID project(int overlap, Double minGoldAccuracy) {
        String body = """
                {"name": "%s", "kind": "CLASSIFICATION", "labels": ["a", "b"], "overlap": %d,
                 "pay": {"perAnnotation": 25, "currency": "GBP", "fundingAccountId": "%s", "minGoldAccuracy": %s}}"""
                .formatted(unique("paid"), overlap, funding, minGoldAccuracy);
        return UUID.fromString(api.admin("POST", "/admin/projects", body).expect(201).body().get("id").asString());
    }

    /** A labeller with a ledger account; returns them and their account. */
    record Paid(Api.Labeller labeller, UUID account) {}

    Paid labeller(String name) {
        Api.Labeller l = api.labeller(unique(name));
        UUID account = UUID.randomUUID();
        api.admin("PUT", "/admin/labellers/" + l.id() + "/ledger-account", "{\"accountId\": \"" + account + "\"}").expect(200);
        return new Paid(l, account);
    }

    /** Annotates everything they are given, with {@code label}, until nothing is left. */
    int work(UUID project, Api.Labeller l, String label) {
        int n = 0;
        while (true) {
            Api.Response r = api.next(project, l);
            if (r.status() == 204) {
                return n;
            }
            api.submit(r.expect(200).body(), l, "{\"label\": \"" + label + "\"}").expect(201);
            n++;
        }
    }

    JsonNode run(UUID project) {
        return api.admin("POST", "/admin/projects/" + project + "/payouts", null).expect(200).body();
    }

    @Test
    void eachLabellerIsPaidForEachAnnotationOnceAndOnlyNewWorkIsPaidLater() {
        UUID project = project(2, null);
        api.importItems(project, jsonl(3, "t")).expect(200);
        Paid ana = labeller("ana");
        Paid ben = labeller("ben");
        work(project, ana.labeller(), "a");
        work(project, ben.labeller(), "a");

        JsonNode first = run(project);
        assertThat(first.get("payouts")).hasSize(2).allSatisfy(p -> {
            assertThat(p.get("status").asString()).isEqualTo("PAID");
            assertThat(p.get("annotations").asInt()).isEqualTo(3);
            assertThat(p.get("amount").asLong()).isEqualTo(75);
            assertThat(p.get("attempts").asInt()).isEqualTo(1);
        });
        List<StubLedger.Transfer> sent = ledger.from(funding);
        assertThat(sent).hasSize(2).allSatisfy(t -> assertThat(t.amount()).isEqualTo(75));
        assertThat(sent).extracting(StubLedger.Transfer::creditAccountId).containsExactlyInAnyOrder(ana.account(), ben.account());
        assertThat(sent).extracting(StubLedger.Transfer::idempotencyKey)
                .containsExactlyInAnyOrderElementsOf(first.get("payouts").valueStream().map(p -> p.get("id").asString()).toList());

        assertThat(run(project).get("payouts")).as("nothing new to pay").isEmpty();
        assertThat(ledger.from(funding)).hasSize(2);

        api.importItems(project, "{\"externalId\": \"more\", \"text\": \"more\"}").expect(200);
        work(project, ana.labeller(), "a");
        JsonNode later = run(project);
        assertThat(later.get("payouts")).singleElement().satisfies(p -> {
            assertThat(p.get("labellerId").asString()).isEqualTo(ana.labeller().id().toString());
            assertThat(p.get("annotations").asInt()).isEqualTo(1);
            assertThat(p.get("amount").asLong()).isEqualTo(25);
        });

        JsonNode own = api.send("GET", "/api/v1/payouts", null, null, "Authorization", "Bearer " + ana.labeller().key()).expect(200).body();
        assertThat(own).hasSize(2).allSatisfy(p -> assertThat(p.get("labellerId").asString()).isEqualTo(ana.labeller().id().toString()));
    }

    @Test
    void aLabellerWithoutALedgerAccountWaitsAndIsPaidOnceTheyHaveOne() {
        UUID project = project(1, null);
        api.importItems(project, jsonl(2, "t")).expect(200);
        Api.Labeller cy = api.labeller(unique("cy"));
        work(project, cy, "a");
        JsonNode r = run(project);
        assertThat(r.get("payouts")).isEmpty();
        assertThat(r.get("skipped")).singleElement().satisfies(s -> {
            assertThat(s.get("annotations").asInt()).isEqualTo(2);
            assertThat(s.get("reason").asString()).contains("no ledger account");
        });
        UUID account = UUID.randomUUID();
        api.admin("PUT", "/admin/labellers/" + cy.id() + "/ledger-account", "{\"accountId\": \"" + account + "\"}").expect(200);
        assertThat(run(project).get("payouts")).singleElement().satisfies(p -> assertThat(p.get("amount").asLong()).isEqualTo(50));
    }

    @Test
    void aLabellerConfidentlyBelowTheGoldBarIsHeld() {
        UUID project = project(1, 0.8);
        api.importItems(project, """
                {"externalId": "g0", "text": "gold 0", "gold": {"label": "a"}}
                {"externalId": "g1", "text": "gold 1", "gold": {"label": "a"}}
                {"externalId": "g2", "text": "gold 2", "gold": {"label": "a"}}
                """ + jsonl(30, "t")).expect(200);
        Paid careless = labeller("careless");
        Paid careful = labeller("careful");
        // Gold comes one task in ten: careless gets 2 gold questions in their first 15 tasks, all wrong.
        for (int i = 0; i < 15; i++) {
            api.submit(api.next(project, careless.labeller()).expect(200).body(), careless.labeller(), "{\"label\": \"b\"}").expect(201);
        }
        work(project, careful.labeller(), "a");
        JsonNode r = run(project);
        assertThat(r.get("payouts")).singleElement().satisfies(p ->
                assertThat(p.get("labellerId").asString()).isEqualTo(careful.labeller().id().toString()));
        assertThat(r.get("skipped")).singleElement().satisfies(s -> {
            assertThat(s.get("labellerId").asString()).isEqualTo(careless.labeller().id().toString());
            assertThat(s.get("reason").asString()).startsWith("held: 0 of 2 gold questions right; with 95% confidence at most 66%");
        });
    }

    @Test
    void aPayoutWhoseAnswerWasLostIsPaidOnceWhenSentAgain() {
        UUID project = project(1, null);
        api.importItems(project, jsonl(2, "t")).expect(200);
        Paid ana = labeller("ana");
        work(project, ana.labeller(), "a");
        ledger.script(funding, new StubLedger.Reply.Error(503), new StubLedger.Reply.PostedButLost());

        JsonNode first = run(project).get("payouts").get(0);
        assertThat(first.get("status").asString()).isEqualTo("PENDING");
        assertThat(first.get("failure").asString()).startsWith("will retry: the ledger answered 503");
        payouts.resendPending(); // the ledger posts it, but the answer never arrives
        assertThat(payouts.get(UUID.fromString(first.get("id").asString())).status()).isEqualTo("PENDING");
        payouts.resendPending(); // sent a third time: the ledger replays the transaction it posted

        PayoutService.Payout paid = payouts.get(UUID.fromString(first.get("id").asString()));
        assertThat(paid.status()).isEqualTo("PAID");
        assertThat(paid.attempts()).isEqualTo(3);
        assertThat(ledger.from(funding)).hasSize(3).extracting(StubLedger.Transfer::idempotencyKey).containsOnly(paid.id().toString());
        assertThat(ledger.postedFrom(funding)).as("money moved once").isEqualTo(1);
        assertThat(paid.ledgerTransactionId()).isEqualTo(ledger.from(funding).getLast().transactionId());
    }

    @Test
    void aRefusedPayoutFailsWithTheLedgersReasonAndCanBeRetriedWithTheSameKey() {
        UUID project = project(1, null);
        api.importItems(project, jsonl(1, "t")).expect(200);
        Paid ana = labeller("ana");
        work(project, ana.labeller(), "a");
        ledger.script(funding, new StubLedger.Reply.Error(422));

        JsonNode failed = run(project).get("payouts").get(0);
        assertThat(failed.get("status").asString()).isEqualTo("FAILED");
        assertThat(failed.get("failure").asString()).isEqualTo("the ledger refused (422): stubbed 422");
        assertThat(run(project).get("payouts")).as("a failed payout is not sent again by itself").isEmpty();

        JsonNode retried = api.admin("POST", "/admin/payouts/" + failed.get("id").asString() + "/retry", null).expect(200).body();
        assertThat(retried.get("status").asString()).isEqualTo("PAID");
        assertThat(ledger.from(funding)).extracting(StubLedger.Transfer::idempotencyKey).containsOnly(failed.get("id").asString());
        Api.Response again = api.admin("POST", "/admin/payouts/" + failed.get("id").asString() + "/retry", null);
        assertThat(again.status()).isEqualTo(409);
    }

    @Test
    void concurrentRunsPayEveryAnnotationExactlyOnce() throws Exception {
        UUID project = project(3, null);
        api.importItems(project, jsonl(20, "t")).expect(200);
        List<Paid> people = List.of(labeller("p1"), labeller("p2"), labeller("p3"));
        for (Paid p : people) {
            work(project, p.labeller(), "a");
        }
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<JsonNode>> runs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            runs.add(pool.submit(() -> {
                start.await();
                return run(project);
            }));
        }
        start.countDown();
        for (Future<JsonNode> f : runs) {
            f.get(1, TimeUnit.MINUTES);
        }
        pool.shutdown();

        record Totals(long payouts, long annotations, long amount, long paid) {}
        Totals t = jdbc.sql("""
                        select count(*) as payouts, coalesce(sum(annotations), 0) as annotations, coalesce(sum(amount), 0) as amount,
                               count(*) filter (where status = 'PAID') as paid
                          from payouts where project_id = ?""").param(project).query(Totals.class).single();
        assertThat(t).isEqualTo(new Totals(3, 60, 1500, 3));
        assertThat(ledger.postedFrom(funding)).isEqualTo(3);
    }

    @Test
    void payTermsAreValidatedAndAnUnpaidProjectHasNoPayouts() {
        Api.Response bad = api.admin("POST", "/admin/projects", """
                {"name": "x", "kind": "CLASSIFICATION", "labels": ["a", "b"],
                 "pay": {"perAnnotation": 0, "currency": "pounds", "minGoldAccuracy": 2}}""");
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.body().get("detail").asString()).contains("pay.perAnnotation", "pay.currency", "pay.fundingAccountId", "pay.minGoldAccuracy");
        UUID unpaid = api.project(unique("volunteer"), "CLASSIFICATION", List.of("a", "b"), 1);
        assertThat(api.admin("POST", "/admin/projects/" + unpaid + "/payouts", null).status()).isEqualTo(400);
    }

    // --- what the database refuses ------------------------------------------------------------------

    @Test
    void theDatabaseKeepsPayoutsHonest() {
        UUID project = project(1, null);
        api.importItems(project, jsonl(2, "t")).expect(200);
        Paid ana = labeller("ana");
        Paid ben = labeller("ben");
        api.submit(api.next(project, ana.labeller()).expect(200).body(), ana.labeller(), A).expect(201);
        api.submit(api.next(project, ben.labeller()).expect(200).body(), ben.labeller(), A).expect(201);
        UUID anas = annotationOf(ana);
        UUID bens = annotationOf(ben);
        TransactionTemplate tx = new TransactionTemplate(transactions);

        assertThat(attempt(() -> tx.executeWithoutResult(s -> insertPayout(project, ana, 1, anas))))
                .as("a correct payout").isEqualTo("allowed");
        assertThat(attempt(() -> tx.executeWithoutResult(s -> insertPayout(project, ana, 1, anas))))
                .as("the same annotation paid twice").contains("duplicate key");
        assertThat(attempt(() -> tx.executeWithoutResult(s -> insertPayout(project, ana, 1, bens))))
                .as("someone else's annotation").contains("by someone else");
        assertThat(attempt(() -> tx.executeWithoutResult(s -> insertPayout(project, ben, 2, bens))))
                .as("more annotations claimed than listed").contains("says 2 annotations but lists 1");
        assertThat(attempt(() -> appJdbc.sql("""
                        insert into payouts (id, project_id, labeller_id, annotations, per_annotation, amount, currency,
                                             debit_account_id, credit_account_id, status, created_by, created_at)
                        values (?, ?, ?, 1, 25, 1000, 'GBP', ?, ?, 'PENDING', 'x', now())""")
                .params(UUID.randomUUID(), project, ben.labeller().id(), funding, ben.account()).update()))
                .as("an amount that isn't annotations x rate").contains("check constraint");

        UUID payout = jdbc.sql("select payout_id from payout_annotations where annotation_id = ?").param(anas).query(UUID.class).single();
        jdbc.sql("update payouts set status = 'PAID', ledger_transaction_id = ? where id = ?").params(UUID.randomUUID(), payout).update();
        assertThat(attempt(() -> appJdbc.sql("update payouts set status = 'FAILED', ledger_transaction_id = null where id = ?").param(payout).update()))
                .contains("is paid and cannot change");
        assertThat(attempt(() -> appJdbc.sql("update payouts set amount = 1 where id = ?").param(payout).update()))
                .contains("permission denied");
        assertThat(attempt(() -> appJdbc.sql("delete from payout_annotations where payout_id = ?").param(payout).update()))
                .contains("permission denied");
    }

    UUID annotationOf(Paid p) {
        return jdbc.sql("select id from annotations where labeller_id = ?").param(p.labeller().id()).query(UUID.class).single();
    }

    void insertPayout(UUID project, Paid to, int annotations, UUID listed) {
        UUID id = UUID.randomUUID();
        appJdbc.sql("""
                        insert into payouts (id, project_id, labeller_id, annotations, per_annotation, amount, currency,
                                             debit_account_id, credit_account_id, status, created_by, created_at)
                        values (?, ?, ?, ?, 25, ?, 'GBP', ?, ?, 'PENDING', 'test', now())""")
                .params(id, project, to.labeller().id(), annotations, annotations * 25L, funding, to.account()).update();
        appJdbc.sql("insert into payout_annotations (annotation_id, payout_id) values (?, ?)").params(listed, id).update();
    }

    /** What the database said, if it refused. (A check deferred to commit fails the commit, not the statement.) */
    static String attempt(Runnable r) {
        try {
            r.run();
            return "allowed";
        } catch (RuntimeException e) {
            Throwable root = e;
            while (root.getCause() != null) {
                root = root.getCause();
            }
            return root.getMessage();
        }
    }
}
