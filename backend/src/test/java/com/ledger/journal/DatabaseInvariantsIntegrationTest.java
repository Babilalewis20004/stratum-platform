package com.ledger.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledger.TestcontainersConfiguration;
import com.ledger.account.Account;
import com.ledger.account.AccountService;
import com.ledger.account.AccountType;
import com.ledger.account.Direction;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Bypasses the application and writes raw SQL, proving the database itself enforces the
 * ledger invariants even if application code is buggy or someone connects directly.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class DatabaseInvariantsIntegrationTest {

    @Autowired
    AccountService accounts;
    @Autowired
    JournalService journal;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    TransactionTemplate tx;

    Account cash;
    Account alice;

    @BeforeEach
    void setUp() {
        cash = accounts.create("Cash", AccountType.ASSET, "GBP", false);
        alice = accounts.create("Alice", AccountType.LIABILITY, "GBP", false);
    }

    @Test
    void unbalancedTransactionIsRejectedAtCommit() {
        UUID txId = UUID.randomUUID();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            insertTransaction(txId, "GBP");
            insertEntry(txId, cash.getId(), "GBP", "DEBIT", 100);
            insertEntry(txId, alice.getId(), "GBP", "CREDIT", 99);
        })).hasStackTraceContaining("unbalanced");

        assertThat(countTransactions(txId)).isZero();
    }

    @Test
    void transactionWithoutEntriesIsRejectedAtCommit() {
        UUID txId = UUID.randomUUID();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> insertTransaction(txId, "GBP")))
                .hasStackTraceContaining("at least 2 required");
        assertThat(countTransactions(txId)).isZero();
    }

    @Test
    void balancedRawInsertIsAccepted() {
        UUID txId = UUID.randomUUID();
        tx.executeWithoutResult(s -> {
            insertTransaction(txId, "GBP");
            insertEntry(txId, cash.getId(), "GBP", "DEBIT", 100);
            insertEntry(txId, alice.getId(), "GBP", "CREDIT", 100);
            // Keep cached balances honest so ledger-wide drift checks in other tests still hold.
            jdbc.sql("update accounts set balance_minor_units = balance_minor_units + 100 where id in (?, ?)")
                    .params(cash.getId(), alice.getId()).update();
        });
        assertThat(countTransactions(txId)).isOne();
    }

    @Test
    void ledgerEntriesCannotBeUpdatedOrDeleted() {
        UUID txId = postSampleTransfer();

        assertThatThrownBy(() -> jdbc.sql("update ledger_entries set amount_minor_units = 1 where transaction_id = ?")
                .param(txId).update())
                .hasStackTraceContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("delete from ledger_entries where transaction_id = ?")
                .param(txId).update())
                .hasStackTraceContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("truncate ledger_entries cascade").update())
                .hasStackTraceContaining("append-only");
    }

    @Test
    void journalTransactionsOnlyAllowPostedToReversed() {
        UUID txId = postSampleTransfer();

        assertThatThrownBy(() -> jdbc.sql("update journal_transactions set reference_code = 'X' where id = ?")
                .param(txId).update())
                .hasStackTraceContaining("only status may change");
        assertThatThrownBy(() -> jdbc.sql("delete from journal_transactions where id = ?")
                .param(txId).update())
                .hasStackTraceContaining("append-only");

        jdbc.sql("update journal_transactions set status = 'REVERSED' where id = ?").param(txId).update();
        assertThatThrownBy(() -> jdbc.sql("update journal_transactions set status = 'POSTED' where id = ?")
                .param(txId).update())
                .hasStackTraceContaining("illegal status change");
    }

    @Test
    void entryCurrencyMustMatchAccountCurrency() {
        UUID txId = UUID.randomUUID();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            insertTransaction(txId, "USD");
            insertEntry(txId, cash.getId(), "USD", "DEBIT", 100);   // cash is GBP
            insertEntry(txId, alice.getId(), "USD", "CREDIT", 100);
        })).hasStackTraceContaining("ledger_entries_account_fk");
    }

    @Test
    void nonPositiveAmountsAreRejected() {
        UUID txId = UUID.randomUUID();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            insertTransaction(txId, "GBP");
            insertEntry(txId, cash.getId(), "GBP", "DEBIT", -5);
        })).hasStackTraceContaining("amount_minor_units_check");
    }

    @Test
    void cachedBalanceCannotGoNegativeWhenDisallowed() {
        assertThatThrownBy(() -> jdbc.sql("update accounts set balance_minor_units = -1 where id = ?")
                .param(alice.getId()).update())
                .hasStackTraceContaining("accounts_non_negative");
    }

    private UUID postSampleTransfer() {
        return journal.post(new Posting("DEP-" + UUID.randomUUID(), null, "GBP", List.of(
                new Posting.Leg(cash.getId(), Direction.DEBIT, 1_000),
                new Posting.Leg(alice.getId(), Direction.CREDIT, 1_000)))).transaction().getId();
    }

    private void insertTransaction(UUID id, String currency) {
        jdbc.sql("insert into journal_transactions (id, reference_code, currency, status) values (?, ?, ?, 'POSTED')")
                .params(id, "RAW-" + id, currency).update();
    }

    private void insertEntry(UUID txId, UUID accountId, String currency, String direction, long amount) {
        jdbc.sql("""
                insert into ledger_entries (id, transaction_id, account_id, currency, direction, amount_minor_units)
                values (?, ?, ?, ?, ?, ?)""")
                .params(UUID.randomUUID(), txId, accountId, currency, direction, amount).update();
    }

    private long countTransactions(UUID id) {
        return jdbc.sql("select count(*) from journal_transactions where id = ?").param(id).query(Long.class).single();
    }
}
