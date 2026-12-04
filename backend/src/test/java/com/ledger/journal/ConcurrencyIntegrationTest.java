package com.ledger.journal;

import static com.ledger.account.Direction.CREDIT;
import static com.ledger.account.Direction.DEBIT;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledger.LedgerAuditQueries;
import com.ledger.TestcontainersConfiguration;
import com.ledger.account.Account;
import com.ledger.account.AccountService;
import com.ledger.account.AccountType;
import com.ledger.common.LedgerExceptions.ConflictException;
import com.ledger.common.LedgerExceptions.InsufficientFundsException;
import com.ledger.idempotency.IdempotencyService.Result;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Real concurrency against a real Postgres: many threads released at the same instant.
 * The pool is sized so that every thread holds its own connection and truly contends.
 */
@SpringBootTest(properties = {
        "spring.datasource.hikari.maximum-pool-size=60",
        "ledger.scheduling.enabled=false"})
@Import(TestcontainersConfiguration.class)
class ConcurrencyIntegrationTest {

    private static final int THREADS = 50;

    @Autowired
    AccountService accounts;
    @Autowired
    JournalService journal;
    @Autowired
    TransferService transfers;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    TransactionTemplate tx;

    Account cash;
    Account alice;
    Account bob;

    @BeforeEach
    void setUp() {
        cash = accounts.create("Cash", AccountType.ASSET, "GBP", false);
        alice = accounts.create("Alice", AccountType.LIABILITY, "GBP", false);
        bob = accounts.create("Bob", AccountType.LIABILITY, "GBP", false);
    }

    @Test
    void parallelTransfersNeverLoseUpdatesOrOverdraw() throws Exception {
        deposit(alice, 3_000);

        List<Outcome<Result<TransactionResponse>>> outcomes = runConcurrently(THREADS, i ->
                transfers.transfer("test", UUID.randomUUID().toString(), transfer(alice, bob, 100, "P-" + i)));

        // Exactly 3 000 / 100 = 30 can succeed; every other attempt must be cleanly refused.
        assertThat(outcomes).filteredOn(Outcome::succeeded).hasSize(30);
        assertThat(outcomes).filteredOn(o -> !o.succeeded())
                .allSatisfy(o -> assertThat(o.error()).isInstanceOf(InsufficientFundsException.class))
                .hasSize(20);
        assertThat(balance(alice)).isZero();
        assertThat(balance(bob)).isEqualTo(3_000);
        assertLedgerConsistent();
    }

    @Test
    void opposingTransfersDoNotDeadlock() throws Exception {
        deposit(alice, 100_000);
        deposit(bob, 100_000);

        // Half A->B, half B->A, all released together: the classic deadlock shape.
        List<Outcome<Result<TransactionResponse>>> outcomes = runConcurrently(THREADS, i -> i % 2 == 0
                ? transfers.transfer("test", UUID.randomUUID().toString(), transfer(alice, bob, 70, "AB-" + i))
                : transfers.transfer("test", UUID.randomUUID().toString(), transfer(bob, alice, 30, "BA-" + i)));

        assertThat(outcomes).allSatisfy(o -> assertThat(o.error()).as("unexpected failure").isNull());
        // 25 x 70 out of Alice, 25 x 30 back in.
        assertThat(balance(alice)).isEqualTo(100_000 - 25 * 70 + 25 * 30);
        assertThat(balance(bob)).isEqualTo(100_000 + 25 * 70 - 25 * 30);
        assertLedgerConsistent();
    }

    /**
     * Control experiment: lock the same two rows in OPPOSITE orders (what the service would do
     * without ORDER BY id). Postgres detects the cycle and aborts one transaction, which shows
     * that {@link #opposingTransfersDoNotDeadlock()} would fail without deterministic ordering.
     */
    @Test
    void controlUnorderedLockingDeadlocks() throws Exception {
        CyclicBarrier bothHoldFirstLock = new CyclicBarrier(2);
        UUID[][] orders = {{alice.getId(), bob.getId()}, {bob.getId(), alice.getId()}};

        List<Outcome<Object>> outcomes = runConcurrently(2, i -> tx.execute(s -> {
            lockRow(orders[i][0]);
            await(bothHoldFirstLock);
            lockRow(orders[i][1]);
            return null;
        }));

        assertThat(outcomes).filteredOn(o -> !o.succeeded()).hasSize(1)
                .allSatisfy(o -> assertThat(o.error()).hasStackTraceContaining("deadlock detected"));
    }

    @Test
    void concurrentRetriesWithSameIdempotencyKeyPostExactlyOnce() throws Exception {
        deposit(alice, 10_000);
        String key = UUID.randomUUID().toString();
        TransferRequest req = transfer(alice, bob, 1_000, "IDEM-1");

        List<Outcome<Result<TransactionResponse>>> outcomes =
                runConcurrently(20, i -> transfers.transfer("test", key, req));

        assertThat(outcomes).allSatisfy(o -> assertThat(o.error()).isNull());
        assertThat(outcomes).extracting(o -> o.value().body().id()).containsOnly(outcomes.get(0).value().body().id());
        assertThat(outcomes).filteredOn(o -> !o.value().replayed()).hasSize(1);
        assertThat(jdbc.sql("select count(*) from journal_transactions where reference_code = 'IDEM-1'")
                .query(Long.class).single()).isOne();
        assertThat(balance(alice)).isEqualTo(9_000);
        assertThat(balance(bob)).isEqualTo(1_000);
        assertLedgerConsistent();
    }

    @Test
    void concurrentReversalsOfSameTransactionSucceedOnce() throws Exception {
        UUID original = deposit(alice, 5_000);

        List<Outcome<Result<TransactionResponse>>> outcomes = runConcurrently(10, i ->
                transfers.reverse("test", UUID.randomUUID().toString(), original, null));

        assertThat(outcomes).filteredOn(Outcome::succeeded).hasSize(1);
        assertThat(outcomes).filteredOn(o -> !o.succeeded())
                .allSatisfy(o -> assertThat(o.error()).isInstanceOf(ConflictException.class));
        assertThat(balance(alice)).isZero();
        assertLedgerConsistent();
    }

    // --- helpers -------------------------------------------------------------------------

    record Outcome<T>(T value, Throwable error) {
        boolean succeeded() {
            return error == null;
        }
    }

    interface Task<T> {
        T run(int i) throws Exception;
    }

    /** Starts n threads, releases them simultaneously, and collects every result or error. */
    private static <T> List<Outcome<T>> runConcurrently(int n, Task<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Outcome<T>>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int idx = i;
                Callable<Outcome<T>> c = () -> {
                    ready.countDown();
                    go.await();
                    try {
                        return new Outcome<>(task.run(idx), null);
                    } catch (Throwable t) {
                        return new Outcome<>(null, t);
                    }
                };
                futures.add(pool.submit(c));
            }
            ready.await();
            go.countDown();
            List<Outcome<T>> results = new ArrayList<>();
            for (Future<Outcome<T>> f : futures) {
                results.add(f.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private UUID deposit(Account to, long amount) {
        return journal.post(new Posting("DEP-" + UUID.randomUUID(), null, "GBP", List.of(
                new Posting.Leg(cash.getId(), DEBIT, amount),
                new Posting.Leg(to.getId(), CREDIT, amount)))).transaction().getId();
    }

    private static TransferRequest transfer(Account from, Account to, long amount, String ref) {
        return new TransferRequest(from.getId(), to.getId(), amount, "GBP", ref, null);
    }

    private long balance(Account a) {
        return accounts.get(a.getId()).getBalanceMinorUnits();
    }

    private void lockRow(UUID id) {
        jdbc.sql("select id from accounts where id = ? for update").param(id).query(UUID.class).single();
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void assertLedgerConsistent() {
        assertThat(LedgerAuditQueries.accountsWithBalanceDrift(jdbc)).isEmpty();
        assertThat(LedgerAuditQueries.globalImbalance(jdbc)).isZero();
    }
}
