package com.ledger.journal;

import static com.ledger.account.Direction.CREDIT;
import static com.ledger.account.Direction.DEBIT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ledger.account.AccountType;
import com.ledger.common.LedgerExceptions.LedgerRuleException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PostingTest {

    private final UUID a = UUID.randomUUID();
    private final UUID b = UUID.randomUUID();
    private final UUID c = UUID.randomUUID();

    @Test
    void acceptsBalancedMultiLegPosting() {
        assertThatNoException().isThrownBy(() -> new Posting("REF", null, "GBP", List.of(
                new Posting.Leg(a, DEBIT, 300),
                new Posting.Leg(b, CREDIT, 100),
                new Posting.Leg(c, CREDIT, 200))));
    }

    @Test
    void rejectsUnbalancedPosting() {
        assertThatThrownBy(() -> new Posting("REF", null, "GBP", List.of(
                new Posting.Leg(a, DEBIT, 300),
                new Posting.Leg(b, CREDIT, 299))))
                .isInstanceOf(LedgerRuleException.class)
                .hasMessageContaining("unbalanced");
    }

    @Test
    void rejectsSingleLeg() {
        assertThatThrownBy(() -> new Posting("REF", null, "GBP", List.of(new Posting.Leg(a, DEBIT, 1))))
                .isInstanceOf(LedgerRuleException.class);
    }

    @Test
    void rejectsNonPositiveAmounts() {
        assertThatThrownBy(() -> new Posting("REF", null, "GBP", List.of(
                new Posting.Leg(a, DEBIT, 0),
                new Posting.Leg(b, CREDIT, 0))))
                .isInstanceOf(LedgerRuleException.class)
                .hasMessageContaining("positive");
    }

    @Test
    void rejectsOverflowingLegs() {
        assertThatThrownBy(() -> new Posting("REF", null, "GBP", List.of(
                new Posting.Leg(a, DEBIT, Long.MAX_VALUE),
                new Posting.Leg(a, DEBIT, 1),
                new Posting.Leg(b, CREDIT, 1))))
                .isInstanceOf(LedgerRuleException.class)
                .hasMessageContaining("overflow");
    }

    @Test
    void normalBalanceSideDeterminesSign() {
        assertThat(AccountType.ASSET.signedEffect(DEBIT, 100)).isEqualTo(100);
        assertThat(AccountType.ASSET.signedEffect(CREDIT, 100)).isEqualTo(-100);
        assertThat(AccountType.LIABILITY.signedEffect(CREDIT, 100)).isEqualTo(100);
        assertThat(AccountType.LIABILITY.signedEffect(DEBIT, 100)).isEqualTo(-100);
        assertThat(AccountType.EXPENSE.signedEffect(DEBIT, 100)).isEqualTo(100);
        assertThat(AccountType.REVENUE.signedEffect(CREDIT, 100)).isEqualTo(100);
    }
}
