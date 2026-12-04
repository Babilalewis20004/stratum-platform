package com.ledger.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class MoneyTest {

    @Test
    void addsAndSubtractsInMinorUnits() {
        Money a = Money.of(1050, "GBP");
        Money b = Money.of(250, "GBP");
        assertThat(a.plus(b)).isEqualTo(Money.of(1300, "GBP"));
        assertThat(b.minus(a)).isEqualTo(Money.of(-800, "GBP"));
        assertThat(b.minus(a).isNegative()).isTrue();
    }

    @Test
    void rejectsCurrencyMismatch() {
        assertThatThrownBy(() -> Money.of(1, "GBP").plus(Money.of(1, "USD")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("currency mismatch");
    }

    @Test
    void rejectsInvalidCurrencyCode() {
        assertThatThrownBy(() -> Money.of(1, "gbp")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void detectsOverflowInsteadOfWrapping() {
        assertThatThrownBy(() -> Money.of(Long.MAX_VALUE, "GBP").plus(Money.of(1, "GBP")))
                .isInstanceOf(ArithmeticException.class);
    }
}
