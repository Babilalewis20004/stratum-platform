package com.ledger.common;

/** Domain exceptions mapped to RFC 9457 problem responses by {@link ApiExceptionHandler}. */
public final class LedgerExceptions {

    private LedgerExceptions() {
    }

    /** A requested resource does not exist (HTTP 404). */
    public static class NotFoundException extends RuntimeException {
        public NotFoundException(String message) {
            super(message);
        }
    }

    /** A posting violates a ledger rule, e.g. unbalanced or currency mismatch (HTTP 422). */
    public static class LedgerRuleException extends RuntimeException {
        public LedgerRuleException(String message) {
            super(message);
        }
    }

    /** A posting would take an account below zero when it does not allow negative balances (HTTP 422). */
    public static class InsufficientFundsException extends LedgerRuleException {
        public InsufficientFundsException(String message) {
            super(message);
        }
    }
}
