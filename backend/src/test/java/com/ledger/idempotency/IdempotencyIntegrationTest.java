package com.ledger.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledger.TestcontainersConfiguration;
import com.ledger.account.Account;
import com.ledger.account.AccountService;
import com.ledger.account.AccountType;
import com.ledger.common.LedgerExceptions.IdempotencyKeyReusedException;
import com.ledger.common.LedgerExceptions.InsufficientFundsException;
import com.ledger.journal.TransferRequest;
import com.ledger.journal.TransferService;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class IdempotencyIntegrationTest {

    @Autowired
    AccountService accounts;
    @Autowired
    TransferService transfers;
    @Autowired
    IdempotencyKeyPurger purger;
    @Autowired
    JdbcClient jdbc;

    Account cash;
    Account alice;

    @BeforeEach
    void setUp() {
        cash = accounts.create("Cash", AccountType.ASSET, "GBP", false);
        alice = accounts.create("Alice", AccountType.LIABILITY, "GBP", false);
    }

    @Test
    void keysAreScopedPerClient() {
        String key = UUID.randomUUID().toString();
        var a = transfers.transfer("client-a", key, deposit(100, "SCOPE-A"));
        var b = transfers.transfer("client-b", key, deposit(100, "SCOPE-B"));

        assertThat(a.replayed()).isFalse();
        assertThat(b.replayed()).isFalse();
        assertThat(a.body().id()).isNotEqualTo(b.body().id());
        assertThat(accounts.get(alice.getId()).getBalanceMinorUnits()).isEqualTo(200);
    }

    @Test
    void reusingKeyForADifferentOperationIsRejected() {
        String key = UUID.randomUUID().toString();
        var posted = transfers.transfer("c", key, deposit(100, "OP-1"));

        assertThatThrownBy(() -> transfers.reverse("c", key, posted.body().id(), null))
                .isInstanceOf(IdempotencyKeyReusedException.class);
    }

    @Test
    void failedRequestDoesNotConsumeKey() {
        String key = UUID.randomUUID().toString();
        TransferRequest overdraw = new TransferRequest(alice.getId(), cash.getId(), 50L, "GBP", "FAIL-1", null);

        assertThatThrownBy(() -> transfers.transfer("c", key, overdraw))
                .isInstanceOf(InsufficientFundsException.class);
        assertThat(jdbc.sql("select count(*) from idempotency_keys where idempotency_key = ?")
                .param(key).query(Long.class).single()).isZero();

        // Once funded, a retry with the same key executes for real.
        transfers.transfer("c", UUID.randomUUID().toString(), deposit(50, "FUND-1"));
        var retry = transfers.transfer("c", key, overdraw);
        assertThat(retry.replayed()).isFalse();
        assertThat(accounts.get(alice.getId()).getBalanceMinorUnits()).isZero();
    }

    @Test
    void purgeRemovesOnlyExpiredKeys() {
        String oldKey = UUID.randomUUID().toString();
        String freshKey = UUID.randomUUID().toString();
        transfers.transfer("c", oldKey, deposit(1, "OLD"));
        transfers.transfer("c", freshKey, deposit(1, "FRESH"));
        jdbc.sql("update idempotency_keys set created_at = now() - interval '25 hours' where idempotency_key = ?")
                .param(oldKey).update();

        assertThat(purger.purgeExpired()).isGreaterThanOrEqualTo(1);

        assertThat(jdbc.sql("select idempotency_key from idempotency_keys where idempotency_key in (?, ?)")
                .params(oldKey, freshKey).query(String.class).list()).containsExactly(freshKey);
    }

    private TransferRequest deposit(long amount, String ref) {
        return new TransferRequest(cash.getId(), alice.getId(), amount, "GBP", ref, null);
    }
}
