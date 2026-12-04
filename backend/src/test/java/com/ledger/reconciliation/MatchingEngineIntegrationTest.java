package com.ledger.reconciliation;

import static com.ledger.reconciliation.ReconciliationFixtures.uniqueAmount;
import static com.ledger.reconciliation.ReconciliationFixtures.uniqueRef;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledger.TestcontainersConfiguration;
import com.ledger.account.AccountService;
import com.ledger.journal.JournalService;
import com.ledger.reconciliation.ReconciliationTypes.DiscrepancyReason;
import com.ledger.reconciliation.ReconciliationTypes.MatchMethod;
import com.ledger.reconciliation.ReconciliationTypes.Settlement;
import com.ledger.reconciliation.ReconciliationTypes.SettlementStatus;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class MatchingEngineIntegrationTest {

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

    ReconciliationFixtures f;
    final LocalDate today = LocalDate.now(ZoneOffset.UTC);

    @BeforeEach
    void setUp() {
        f = new ReconciliationFixtures(accounts, journal, imports, store);
        f.setUp();
    }

    @Test
    void referencePassMatchesExactTransaction() {
        String ref = uniqueRef("DEP");
        long amount = uniqueAmount();
        UUID tx = f.deposit(ref, amount);
        Settlement s = f.settlement(ref, "GBP", amount, today);

        engine.run();

        Settlement after = store.get(s.id());
        assertThat(after.status()).isEqualTo(SettlementStatus.MATCHED);
        assertThat(after.matchMethod()).isEqualTo(MatchMethod.REFERENCE);
        assertThat(after.matchedTransactionId()).isEqualTo(tx);
        assertThat(after.version()).isEqualTo(s.version() + 1);
    }

    @Test
    void referencePassFlagsAmountMismatchWithCandidate() {
        String ref = uniqueRef("DEP");
        long amount = uniqueAmount();
        UUID tx = f.deposit(ref, amount);
        Settlement s = f.settlement(ref, "GBP", amount - 150, today);   // bank deducted a fee

        engine.run();

        Settlement after = store.get(s.id());
        assertThat(after.status()).isEqualTo(SettlementStatus.DISCREPANCY);
        assertThat(after.discrepancyReason()).isEqualTo(DiscrepancyReason.AMOUNT_MISMATCH);
        assertThat(after.candidateTransactionId()).isEqualTo(tx);
        assertThat(after.matchedTransactionId()).isNull();
    }

    @Test
    void referencePassFlagsCurrencyMismatch() {
        String ref = uniqueRef("DEP");
        long amount = uniqueAmount();
        f.deposit(ref, amount);
        Settlement s = f.settlement(ref, "USD", amount, today);

        engine.run();

        assertThat(store.get(s.id()).discrepancyReason()).isEqualTo(DiscrepancyReason.CURRENCY_MISMATCH);
    }

    @Test
    void referenceToReversedTransactionIsFlagged() {
        String ref = uniqueRef("DEP");
        long amount = uniqueAmount();
        UUID tx = f.deposit(ref, amount);
        journal.reverse(tx, null, null);
        Settlement s = f.settlement(ref, "GBP", amount, today);

        engine.run();

        Settlement after = store.get(s.id());
        assertThat(after.discrepancyReason()).isEqualTo(DiscrepancyReason.TRANSACTION_REVERSED);
        assertThat(after.candidateTransactionId()).isEqualTo(tx);
    }

    @Test
    void secondSettlementForSameTransactionIsFlaggedAlreadyMatched() {
        String ref = uniqueRef("DEP");
        long amount = uniqueAmount();
        f.deposit(ref, amount);
        Settlement first = f.settlement(ref, "GBP", amount, today);
        Settlement second = f.settlement(ref, "GBP", amount, today);   // bank sent it twice under new ids

        engine.run();

        assertThat(store.get(first.id()).status()).isEqualTo(SettlementStatus.MATCHED);
        assertThat(store.get(second.id()).discrepancyReason()).isEqualTo(DiscrepancyReason.ALREADY_MATCHED);
    }

    @Test
    void amountDatePassMatchesWhenNoReference() {
        long amount = uniqueAmount();
        UUID tx = f.deposit(uniqueRef("DEP"), amount);
        Settlement s = f.settlement(null, "GBP", amount, today.plusDays(1));

        engine.run();

        Settlement after = store.get(s.id());
        assertThat(after.status()).isEqualTo(SettlementStatus.MATCHED);
        assertThat(after.matchMethod()).isEqualTo(MatchMethod.AMOUNT_DATE);
        assertThat(after.matchedTransactionId()).isEqualTo(tx);
    }

    @Test
    void amountDatePassFlagsAmbiguity() {
        long amount = uniqueAmount();
        f.deposit(uniqueRef("DEP"), amount);
        f.deposit(uniqueRef("DEP"), amount);
        Settlement s = f.settlement(null, "GBP", amount, today);

        engine.run();

        assertThat(store.get(s.id()).discrepancyReason()).isEqualTo(DiscrepancyReason.AMBIGUOUS);
    }

    @Test
    void outsideDateWindowStaysUnmatched() {
        long amount = uniqueAmount();
        f.deposit(uniqueRef("DEP"), amount);
        Settlement s = f.settlement(null, "GBP", amount, today.plusDays(10));   // window is ±2 days

        engine.run();

        assertThat(store.get(s.id()).status()).isEqualTo(SettlementStatus.UNMATCHED);
    }

    @Test
    void settlementArrivingBeforeLedgerPostingMatchesOnLaterRun() {
        String ref = uniqueRef("DEP");
        long amount = uniqueAmount();
        Settlement s = f.settlement(ref, "GBP", amount, today);

        engine.run();
        assertThat(store.get(s.id()).status()).isEqualTo(SettlementStatus.UNMATCHED);

        UUID tx = f.deposit(ref, amount);
        engine.run();

        assertThat(store.get(s.id()).matchedTransactionId()).isEqualTo(tx);
    }

    @Test
    void reversalTransactionsAreNeverCandidates() {
        long amount = uniqueAmount();
        UUID tx = f.deposit(uniqueRef("DEP"), amount);
        journal.reverse(tx, null, null);   // both the original (REVERSED) and its reversal are ineligible
        Settlement s = f.settlement(null, "GBP", amount, today);

        engine.run();

        assertThat(store.get(s.id()).status()).isEqualTo(SettlementStatus.UNMATCHED);
    }

    @Test
    void auditTrailRecordsImportAndMatch() {
        String ref = uniqueRef("DEP");
        long amount = uniqueAmount();
        f.deposit(ref, amount);
        Settlement s = f.settlement(ref, "GBP", amount, today);

        engine.run();

        assertThat(store.events(s.id())).extracting(ReconciliationTypes.ReconciliationEvent::eventType)
                .containsExactly("IMPORTED", "MATCHED");
    }
}
