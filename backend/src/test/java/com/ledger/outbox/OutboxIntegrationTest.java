package com.ledger.outbox;

import static com.ledger.account.Direction.CREDIT;
import static com.ledger.account.Direction.DEBIT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledger.TestcontainersConfiguration;
import com.ledger.account.Account;
import com.ledger.account.AccountService;
import com.ledger.account.AccountType;
import com.ledger.common.LedgerExceptions.InsufficientFundsException;
import com.ledger.journal.JournalService;
import com.ledger.journal.Posting;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OutboxIntegrationTest {

    @Autowired
    AccountService accounts;
    @Autowired
    JournalService journal;
    @Autowired
    OutboxRelay relay;
    @Autowired
    JdbcClient jdbc;

    @Test
    void postingWritesAnEventInTheSameTransaction() {
        Account cash = accounts.create("Cash", AccountType.ASSET, "GBP", false);
        Account alice = accounts.create("Alice", AccountType.LIABILITY, "GBP", false);

        UUID tx = journal.post(new Posting("OUTBOX-1", null, "GBP", List.of(
                new Posting.Leg(cash.getId(), DEBIT, 500),
                new Posting.Leg(alice.getId(), CREDIT, 500)))).transaction().getId();

        record Row(String eventType, String payload) {
        }
        Row row = jdbc.sql("select event_type, payload::text as payload from outbox_events where aggregate_id = ?")
                .param(tx).query(Row.class).single();
        assertThat(row.eventType()).isEqualTo(JournalService.EVENT_POSTED);
        assertThat(row.payload()).contains("OUTBOX-1", alice.getId().toString());
    }

    @Test
    void failedPostingWritesNoEvent() {
        Account a = accounts.create("A", AccountType.LIABILITY, "GBP", false);
        Account b = accounts.create("B", AccountType.LIABILITY, "GBP", false);
        long before = countEvents();

        assertThatThrownBy(() -> journal.post(new Posting("OUTBOX-FAIL", null, "GBP", List.of(
                new Posting.Leg(a.getId(), DEBIT, 1),
                new Posting.Leg(b.getId(), CREDIT, 1))))).isInstanceOf(InsufficientFundsException.class);

        assertThat(countEvents()).isEqualTo(before);
    }

    @Test
    void reversalEmitsPostedAndReversedEvents() {
        Account cash = accounts.create("Cash", AccountType.ASSET, "GBP", false);
        Account alice = accounts.create("Alice", AccountType.LIABILITY, "GBP", false);
        UUID tx = journal.post(new Posting("OUTBOX-REV", null, "GBP", List.of(
                new Posting.Leg(cash.getId(), DEBIT, 10),
                new Posting.Leg(alice.getId(), CREDIT, 10)))).transaction().getId();
        UUID reversal = journal.reverse(tx, null, null).transaction().getId();

        assertThat(jdbc.sql("select event_type from outbox_events where aggregate_id = ? order by id")
                .param(tx).query(String.class).list())
                .containsExactly(JournalService.EVENT_POSTED, JournalService.EVENT_REVERSED);
        assertThat(jdbc.sql("select count(*) from outbox_events where aggregate_id = ?")
                .param(reversal).query(Long.class).single()).isOne();
    }

    @Test
    void relayPublishesPendingEvents() {
        Account cash = accounts.create("Cash", AccountType.ASSET, "GBP", false);
        Account alice = accounts.create("Alice", AccountType.LIABILITY, "GBP", false);
        UUID tx = journal.post(new Posting("OUTBOX-RELAY", null, "GBP", List.of(
                new Posting.Leg(cash.getId(), DEBIT, 1),
                new Posting.Leg(alice.getId(), CREDIT, 1)))).transaction().getId();

        // Drain (the scheduled relay may already have published it, which is equally fine).
        while (relay.relayBatch() > 0) {
            // keep going until the backlog is empty
        }

        assertThat(jdbc.sql("select published_at is not null from outbox_events where aggregate_id = ?")
                .param(tx).query(Boolean.class).single()).isTrue();
    }

    private long countEvents() {
        return jdbc.sql("select count(*) from outbox_events").query(Long.class).single();
    }
}
