package com.ledger.reconciliation;

import static com.ledger.account.Direction.CREDIT;
import static com.ledger.account.Direction.DEBIT;

import com.ledger.account.Account;
import com.ledger.account.AccountService;
import com.ledger.account.AccountType;
import com.ledger.journal.JournalService;
import com.ledger.journal.Posting;
import com.ledger.reconciliation.ReconciliationTypes.ImportResult;
import com.ledger.reconciliation.ReconciliationTypes.Settlement;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/** Builds ledger transactions and bank settlements for reconciliation tests. */
final class ReconciliationFixtures {

    static final String SOURCE = "TEST_BANK";
    static final String HEADER = "external_reference,ledger_reference,currency,amount_minor_units,settlement_date\n";

    private final AccountService accounts;
    private final JournalService journal;
    private final SettlementImportService imports;
    private final SettlementStore store;
    private Account cashGbp;
    private Account customerGbp;
    private Account cashUsd;
    private Account customerUsd;

    ReconciliationFixtures(AccountService accounts, JournalService journal, SettlementImportService imports,
                           SettlementStore store) {
        this.accounts = accounts;
        this.journal = journal;
        this.imports = imports;
        this.store = store;
    }

    void setUp() {
        cashGbp = accounts.create("Cash GBP", AccountType.ASSET, "GBP", false);
        customerGbp = accounts.create("Customer GBP", AccountType.LIABILITY, "GBP", false);
        cashUsd = accounts.create("Cash USD", AccountType.ASSET, "USD", false);
        customerUsd = accounts.create("Customer USD", AccountType.LIABILITY, "USD", false);
    }

    /** A unique, implausible amount, so amount+date matching only ever sees this test's rows. */
    static long uniqueAmount() {
        return ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_000_000_000L);
    }

    static String uniqueRef(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** A customer deposit: debit cash, credit customer. Its gross amount equals {@code amount}. */
    UUID deposit(String reference, long amount) {
        return post(reference, "GBP", amount);
    }

    UUID post(String reference, String currency, long amount) {
        Account cash = "USD".equals(currency) ? cashUsd : cashGbp;
        Account customer = "USD".equals(currency) ? customerUsd : customerGbp;
        return journal.post(new Posting(reference, null, currency, List.of(
                new Posting.Leg(cash.getId(), DEBIT, amount),
                new Posting.Leg(customer.getId(), CREDIT, amount)))).transaction().getId();
    }

    ImportResult importCsv(String csvBody) {
        return imports.importCsv(SOURCE, "test.csv",
                new ByteArrayInputStream((HEADER + csvBody).getBytes(StandardCharsets.UTF_8)), "reconciler");
    }

    /** Imports one settlement line and returns it as stored. */
    Settlement settlement(String ledgerRef, String currency, long amount, LocalDate date) {
        String externalRef = uniqueRef("BANK");
        importCsv(externalRef + "," + (ledgerRef == null ? "" : ledgerRef) + "," + currency + "," + amount + ","
                + date + "\n");
        return store.findBySourceAndReference(SOURCE, externalRef).orElseThrow();
    }

    Account customerGbp() {
        return customerGbp;
    }
}
