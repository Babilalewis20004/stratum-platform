package com.ledger.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class IdempotencyServiceTest {

    @Test
    void canonicalFormIsUnambiguous() {
        // Naive "a|b" joining would make these two requests hash identically.
        assertThat(IdempotencyService.canonical("op", "a|b", "c"))
                .isNotEqualTo(IdempotencyService.canonical("op", "a", "b|c"));
    }

    @Test
    void canonicalFormDistinguishesOperations() {
        assertThat(IdempotencyService.canonical("transfer", "x"))
                .isNotEqualTo(IdempotencyService.canonical("reverse", "x"));
    }

    @Test
    void absentValueDiffersFromLiteralNullAndEmpty() {
        String absent = IdempotencyService.canonical("op", (Object) null);
        assertThat(absent).isNotEqualTo(IdempotencyService.canonical("op", "null"));
        assertThat(absent).isNotEqualTo(IdempotencyService.canonical("op", ""));
    }

    @Test
    void sha256IsHex64() {
        assertThat(IdempotencyService.sha256("x")).hasSize(64).matches("[0-9a-f]+");
    }
}
