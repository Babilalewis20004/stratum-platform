package com.ledger.reconciliation;

import static com.ledger.reconciliation.ReconciliationFixtures.uniqueRef;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledger.TestcontainersConfiguration;
import com.ledger.account.AccountService;
import com.ledger.common.LedgerExceptions.InvalidRequestException;
import com.ledger.journal.JournalService;
import com.ledger.reconciliation.ReconciliationTypes.ImportResult;
import com.ledger.reconciliation.ReconciliationTypes.RowError;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class CsvImportIntegrationTest {

    @Autowired
    AccountService accounts;
    @Autowired
    JournalService journal;
    @Autowired
    SettlementImportService imports;
    @Autowired
    SettlementStore store;

    ReconciliationFixtures f;

    @BeforeEach
    void setUp() {
        f = new ReconciliationFixtures(accounts, journal, imports, store);
    }

    @Test
    void validRowsImportAndInvalidRowsAreReportedIndividually() {
        String a = uniqueRef("A");
        String b = uniqueRef("B");
        ImportResult r = f.importCsv(String.join("\n",
                a + ",DEP-1,GBP,1000,2026-12-01",
                b + ",,USD,250,2026-12-02",                 // ledger_reference is optional
                uniqueRef("C") + ",,XXX,100,2026-12-01",     // unknown currency
                uniqueRef("D") + ",,GBP,-5,2026-12-01",      // non-positive
                uniqueRef("E") + ",,GBP,12.50,2026-12-01",   // decimals are not minor units
                uniqueRef("F") + ",,GBP,100,01/12/2026",     // not ISO date
                ",,GBP,100,2026-12-01",                      // missing external_reference
                uniqueRef("G") + ",GBP,100"));               // wrong column count

        assertThat(r.totalRows()).isEqualTo(8);
        assertThat(r.acceptedRows()).isEqualTo(2);
        assertThat(r.rejectedRows()).isEqualTo(6);
        assertThat(r.errors()).extracting(RowError::row).containsExactly(3, 4, 5, 6, 7, 8);
        assertThat(r.errors()).extracting(RowError::message).anySatisfy(m -> assertThat(m).contains("currency"));
        assertThat(store.findBySourceAndReference(ReconciliationFixtures.SOURCE, b).orElseThrow().ledgerReference())
                .isNull();
    }

    @Test
    void reUploadingTheSameFileIsHarmless() {
        String body = uniqueRef("X") + ",,GBP,100,2026-12-01\n" + uniqueRef("Y") + ",,GBP,200,2026-12-01";
        ImportResult first = f.importCsv(body);
        ImportResult second = f.importCsv(body);

        assertThat(first.acceptedRows()).isEqualTo(2);
        assertThat(second.acceptedRows()).isZero();
        assertThat(second.duplicateRows()).isEqualTo(2);
    }

    @Test
    void missingRequiredColumnIsRejectedWholesale() {
        assertThatThrownBy(() -> imports.importCsv("TEST_BANK", "bad.csv",
                new ByteArrayInputStream("external_reference,currency\nX,GBP\n".getBytes(StandardCharsets.UTF_8)),
                "reconciler"))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("amount_minor_units");
    }

    @Test
    void invalidSourceIsRejected() {
        assertThatThrownBy(() -> imports.importCsv("bad source!", "x.csv",
                new ByteArrayInputStream(ReconciliationFixtures.HEADER.getBytes(StandardCharsets.UTF_8)), "r"))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void importIsRetrievableWithItsErrors() {
        ImportResult r = f.importCsv(uniqueRef("Q") + ",,ZZZ,1,2026-12-01");
        ImportResult fetched = store.getImport(r.importId());
        assertThat(fetched.rejectedRows()).isOne();
        assertThat(fetched.errors()).hasSize(1);
        assertThat(fetched.importedBy()).isEqualTo("reconciler");
    }
}
