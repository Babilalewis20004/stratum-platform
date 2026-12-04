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

    /** The request is malformed in a way bean validation can't express, e.g. a bad cursor or CSV header (HTTP 400). */
    public static class InvalidRequestException extends RuntimeException {
        public InvalidRequestException(String message) {
            super(message);
        }
    }

    /** A webhook failed signature or timestamp verification (HTTP 401). Message is not shown to the caller. */
    public static class WebhookAuthenticationException extends RuntimeException {
        public WebhookAuthenticationException(String message) {
            super(message);
        }
    }

    /** The request conflicts with the current state, e.g. reversing an already-reversed transaction (HTTP 409). */
    public static class ConflictException extends RuntimeException {
        public ConflictException(String message) {
            super(message);
        }
    }

    /** An Idempotency-Key was reused with a different request payload (HTTP 422). */
    public static class IdempotencyKeyReusedException extends RuntimeException {
        public IdempotencyKeyReusedException(String message) {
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
