package com.ledger.journal;

import com.ledger.account.Direction;
import com.ledger.common.LedgerExceptions.LedgerRuleException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * A request to post a balanced, single-currency journal transaction with two or more legs.
 * The constructor enforces the application-layer invariants; the database re-checks them.
 */
public record Posting(String referenceCode, String description, String currency, List<Leg> legs) {

    public record Leg(UUID accountId, Direction direction, long amountMinorUnits) {
        public Leg {
            Objects.requireNonNull(accountId, "accountId");
            Objects.requireNonNull(direction, "direction");
        }
    }

    public Posting {
        Objects.requireNonNull(referenceCode, "referenceCode");
        Objects.requireNonNull(currency, "currency");
        legs = List.copyOf(Objects.requireNonNull(legs, "legs"));
        validate(legs);
    }

    private static void validate(List<Leg> legs) {
        if (legs.size() < 2) {
            throw new LedgerRuleException("a journal transaction needs at least 2 legs");
        }
        long debits = 0;
        long credits = 0;
        for (Leg leg : legs) {
            if (leg.amountMinorUnits() <= 0) {
                throw new LedgerRuleException("leg amounts must be positive: " + leg.amountMinorUnits());
            }
            try {
                if (leg.direction() == Direction.DEBIT) {
                    debits = Math.addExact(debits, leg.amountMinorUnits());
                } else {
                    credits = Math.addExact(credits, leg.amountMinorUnits());
                }
            } catch (ArithmeticException e) {
                throw new LedgerRuleException("leg amounts overflow");
            }
        }
        if (debits != credits) {
            throw new LedgerRuleException("unbalanced posting: debits=" + debits + " credits=" + credits);
        }
    }
}
