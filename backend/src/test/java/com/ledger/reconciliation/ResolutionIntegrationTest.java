package com.ledger.reconciliation;

import static com.ledger.reconciliation.ReconciliationFixtures.uniqueAmount;
import static com.ledger.reconciliation.ReconciliationFixtures.uniqueRef;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledger.TestcontainersConfiguration;
import com.ledger.account.AccountService;
import com.ledger.common.LedgerExceptions.ConflictException;
import com.ledger.common.LedgerExceptions.LedgerRuleException;
import com.ledger.journal.JournalService;
import com.ledger.reconciliation.ReconciliationTypes.MatchMethod;
import com.ledger.reconciliation.ReconciliationTypes.ReconciliationEvent;
import com.ledger.reconciliation.ReconciliationTypes.Settlement;
import com.ledger.reconciliation.ReconciliationTypes.SettlementStatus;
import java.time.LocalDate;
import java.time.ZoneOffset;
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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ResolutionIntegrationTest {

    @Autowired
    AccountService accounts;
    @Autowired
    JournalService journal;
    @Autowired
    SettlementImportService imports;
    @Autowired
    SettlementStore store;
    @Autowired
    MatchingEngine engine;
    @Autowired
    ResolutionService resolutions;
    @Autowired
    JdbcClient jdbc;

    ReconciliationFixtures f;
    final LocalDate today = LocalDate.now(ZoneOffset.UTC);

    @BeforeEach
    void setUp() {
        f = new ReconciliationFixtures(accounts, journal, imports, store);
        f.setUp();
    }

    /** A settlement flagged AMOUNT_MISMATCH against tx (bank deducted a 150 fee). */
    private Settlement discrepancy(String ref, long amount) {
        Settlement s = f.settlement(ref, "GBP", amount - 150, today);
        engine.run();
        Settlement flagged = store.get(s.id());
        assertThat(flagged.status()).isEqualTo(SettlementStatus.DISCREPANCY);
        return flagged;
    }

    @Test
    void manualMatchWithNoteResolvesAmountMismatch() {
        String ref = uniqueRef("DEP");
        long amount = uniqueAmount();
        UUID tx = f.deposit(ref, amount);
        Settlement s = discrepancy(ref, amount);

        Settlement matched = resolutions.manualMatch(s.id(), tx, s.version(), "bank fee of 1.50", "rita");

        assertThat(matched.status()).isEqualTo(SettlementStatus.MATCHED);
        assertThat(matched.matchMethod()).isEqualTo(MatchMethod.MANUAL);
        assertThat(matched.discrepancyReason()).isNull();
        assertThat(matched.resolvedBy()).isEqualTo("rita");
        assertThat(matched.resolvedAt()).isNotNull();
        assertThat(store.events(s.id())).extracting(ReconciliationEvent::eventType)
                .containsExactly("IMPORTED", "DISCREPANCY_FLAGGED", "MATCHED");
    }

    @Test
    void amountDifferenceRequiresNote() {
        String ref = uniqueRef("DEP");
        long amount = uniqueAmount();
        UUID tx = f.deposit(ref, amount);
        Settlement s = discrepancy(ref, amount);

        assertThatThrownBy(() -> resolutions.manualMatch(s.id(), tx, s.version(), " ", "rita"))
                .isInstanceOf(LedgerRuleException.class).hasMessageContaining("note");
    }

    @Test
    void staleVersionIsRejected() {
        String ref = uniqueRef("DEP");
        long amount = uniqueAmount();
        UUID tx = f.deposit(ref, amount);
        Settlement s = discrepancy(ref, amount);

        assertThatThrownBy(() -> resolutions.manualMatch(s.id(), tx, s.version() - 1, "fee", "rita"))
                .isInstanceOf(ConflictException.class).hasMessageContaining("modified by someone else");
    }

    @Test
    void cannotMatchTransactionAlreadyMatchedElsewhere() {
        String ref = uniqueRef("DEP");
        long amount = uniqueAmount();
        UUID tx = f.deposit(ref, amount);
        Settlement good = f.settlement(ref, "GBP", amount, today);
        engine.run();
        assertThat(store.get(good.id()).status()).isEqualTo(SettlementStatus.MATCHED);

        Settlement other = f.settlement(null, "GBP", uniqueAmount(), today);
        assertThatThrownBy(() -> resolutions.manualMatch(other.id(), tx, other.version(), "x", "rita"))
                .isInstanceOf(ConflictException.class).hasMessageContaining("already matched");
    }

    @Test
    void cannotMatchAcrossCurrencies() {
        String ref = uniqueRef("DEP");
        long amount = uniqueAmount();
        UUID tx = f.deposit(ref, amount);
        Settlement usd = f.settlement(null, "USD", amount, today);

        assertThatThrownBy(() -> resolutions.manualMatch(usd.id(), tx, usd.version(), "x", "rita"))
                .isInstanceOf(LedgerRuleException.class).hasMessageContaining("currency");
    }

    @Test
    void writeOffRequiresNoteAndClosesTheItem() {
        Settlement s = f.settlement(null, "GBP", uniqueAmount(), today);

        assertThatThrownBy(() -> resolutions.writeOff(s.id(), s.version(), "", "rita"))
                .isInstanceOf(LedgerRuleException.class);

        Settlement off = resolutions.writeOff(s.id(), s.version(), "duplicate bank line, confirmed with bank", "rita");
        assertThat(off.status()).isEqualTo(SettlementStatus.WRITTEN_OFF);
        assertThat(off.resolvedBy()).isEqualTo("rita");

        UUID tx = f.deposit(uniqueRef("DEP"), s.amountMinorUnits());
        assertThatThrownBy(() -> resolutions.manualMatch(s.id(), tx, off.version(), "x", "rita"))
                .isInstanceOf(ConflictException.class).hasMessageContaining("WRITTEN_OFF");
    }

    @Test
    void auditTrailCannotBeTamperedWith() {
        Settlement s = f.settlement(null, "GBP", uniqueAmount(), today);
        assertThatThrownBy(() -> jdbc.sql("delete from reconciliation_events where settlement_id = ?")
                .param(s.id()).update()).hasStackTraceContaining("append-only");
    }

    @Test
    void concurrentManualMatchesOfOneTransactionLetExactlyOneWin() throws Exception {
        long amount = uniqueAmount();
        UUID tx = f.deposit(uniqueRef("DEP"), amount);
        List<Settlement> rivals = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            rivals.add(f.settlement(null, "GBP", uniqueAmount(), today.plusDays(30)));  // out of any window
        }

        ExecutorService pool = Executors.newFixedThreadPool(rivals.size());
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Throwable>> results = new ArrayList<>();
        for (Settlement s : rivals) {
            results.add(pool.submit(() -> {
                go.await();
                try {
                    resolutions.manualMatch(s.id(), tx, s.version(), "forced", "reviewer");
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            }));
        }
        go.countDown();
        List<Throwable> errors = new ArrayList<>();
        for (Future<Throwable> r : results) {
            errors.add(r.get(30, TimeUnit.SECONDS));
        }
        pool.shutdownNow();

        assertThat(errors).filteredOn(e -> e == null).hasSize(1);
        assertThat(errors).filteredOn(e -> e != null)
                .allSatisfy(e -> assertThat(e).isInstanceOf(ConflictException.class));
        assertThat(jdbc.sql("select count(*) from external_settlements where matched_transaction_id = ?")
                .param(tx).query(Long.class).single()).isOne();
    }
}
