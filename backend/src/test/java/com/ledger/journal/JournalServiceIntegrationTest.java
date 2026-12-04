package com.ledger.journal;

import static com.ledger.account.Direction.CREDIT;
import static com.ledger.account.Direction.DEBIT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledger.LedgerAuditQueries;
import com.ledger.TestcontainersConfiguration;
import com.ledger.account.Account;
import com.ledger.account.AccountService;
import com.ledger.account.AccountType;
import com.ledger.common.LedgerExceptions.InsufficientFundsException;
import com.ledger.common.LedgerExceptions.LedgerRuleException;
import com.ledger.common.LedgerExceptions.NotFoundException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class JournalServiceIntegrationTest {

    @Autowired
    AccountService accounts;
    @Autowired
    JournalService journal;
    @Autowired
    JdbcClient jdbc;

    Account cash;
    Account alice;
    Account bob;

    @BeforeEach
    void setUp() {
        cash = accounts.create("Cash at bank", AccountType.ASSET, "GBP", false);
        alice = accounts.create("Alice", AccountType.LIABILITY, "GBP", false);
        bob = accounts.create("Bob", AccountType.LIABILITY, "GBP", false);
        // Customer deposit: bank cash goes up (debit asset), we owe Alice more (credit liability).
        journal.post(twoLeg("DEP-" + UUID.randomUUID(), cash.getId(), alice.getId(), 10_000));
    }

    @Test
    void transferMovesMoneyAndKeepsLedgerConsistent() {
        var posted = journal.post(twoLeg("TRF-1", alice.getId(), bob.getId(), 2_500));

        assertThat(posted.entries()).hasSize(2);
        assertThat(accounts.get(alice.getId()).getBalanceMinorUnits()).isEqualTo(7_500);
        assertThat(accounts.get(bob.getId()).getBalanceMinorUnits()).isEqualTo(2_500);
        assertThat(accounts.get(cash.getId()).getBalanceMinorUnits()).isEqualTo(10_000);

        assertThat(LedgerAuditQueries.accountsWithBalanceDrift(jdbc)).isEmpty();
        assertThat(LedgerAuditQueries.globalImbalance(jdbc)).isZero();
    }

    @Test
    void overdraftIsRejectedAndNothingIsPersisted() {
        String ref = "TRF-OVERDRAFT-" + UUID.randomUUID();

        assertThatThrownBy(() -> journal.post(twoLeg(ref, bob.getId(), alice.getId(), 1)))
                .isInstanceOf(InsufficientFundsException.class);

        assertThat(accounts.get(bob.getId()).getBalanceMinorUnits()).isZero();
        assertThat(accounts.get(alice.getId()).getBalanceMinorUnits()).isEqualTo(10_000);
        assertThat(jdbc.sql("select count(*) from journal_transactions where reference_code = ?")
                .param(ref).query(Long.class).single()).isZero();
    }

    @Test
    void accountsAllowingNegativeCanGoBelowZero() {
        Account clearing = accounts.create("Clearing", AccountType.LIABILITY, "GBP", true);
        journal.post(twoLeg("CLR-1", clearing.getId(), alice.getId(), 500));
        assertThat(accounts.get(clearing.getId()).getBalanceMinorUnits()).isEqualTo(-500);
    }

    @Test
    void currencyMismatchIsRejected() {
        Account usd = accounts.create("Carol USD", AccountType.LIABILITY, "USD", false);
        assertThatThrownBy(() -> journal.post(twoLeg("FX-1", alice.getId(), usd.getId(), 100)))
                .isInstanceOf(LedgerRuleException.class)
                .hasMessageContaining("USD");
    }

    @Test
    void unknownAccountIsRejected() {
        assertThatThrownBy(() -> journal.post(twoLeg("X-1", alice.getId(), UUID.randomUUID(), 100)))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void multiLegPostingOnSameAccountIsJudgedOnNetEffect() {
        // Alice: -10 000 +4 000 = -6 000 net -> balance 4 000 (allowed); Bob +6 000.
        journal.post(new Posting("SPLIT-1", null, "GBP", List.of(
                new Posting.Leg(alice.getId(), DEBIT, 10_000),
                new Posting.Leg(alice.getId(), CREDIT, 4_000),
                new Posting.Leg(bob.getId(), CREDIT, 6_000))));
        assertThat(accounts.get(alice.getId()).getBalanceMinorUnits()).isEqualTo(4_000);
        assertThat(accounts.get(bob.getId()).getBalanceMinorUnits()).isEqualTo(6_000);
        assertThat(LedgerAuditQueries.accountsWithBalanceDrift(jdbc)).isEmpty();
    }

    private static Posting twoLeg(String ref, UUID debit, UUID credit, long amount) {
        return new Posting(ref, null, "GBP", List.of(
                new Posting.Leg(debit, DEBIT, amount),
                new Posting.Leg(credit, CREDIT, amount)));
    }
}
