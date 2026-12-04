package com.ledger.account;

/**
 * Account classes with their normal-balance side. An entry on the normal side increases the
 * account's balance; an entry on the opposite side decreases it.
 */
public enum AccountType {
    ASSET(Direction.DEBIT),
    EXPENSE(Direction.DEBIT),
    LIABILITY(Direction.CREDIT),
    EQUITY(Direction.CREDIT),
    REVENUE(Direction.CREDIT);

    private final Direction normalSide;

    AccountType(Direction normalSide) {
        this.normalSide = normalSide;
    }

    public Direction normalSide() {
        return normalSide;
    }

    /** Signed effect on the balance of an entry with the given direction and positive amount. */
    public long signedEffect(Direction direction, long amountMinorUnits) {
        return direction == normalSide ? amountMinorUnits : Math.negateExact(amountMinorUnits);
    }
}
