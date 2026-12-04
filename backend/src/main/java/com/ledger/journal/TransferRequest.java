package com.ledger.journal;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.UUID;

/**
 * A two-leg transfer: debits one account and credits another for the same amount.
 * The effect on each balance follows the account type's normal side; e.g. moving money
 * between two customer LIABILITY accounts debits the payer and credits the payee.
 */
public record TransferRequest(
        @NotNull UUID debitAccountId,
        @NotNull UUID creditAccountId,
        @NotNull @Positive Long amountMinorUnits,
        @NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
        @NotBlank @Size(max = 64) String referenceCode,
        @Size(max = 500) String description) {
}
