package com.ledger.common;

import com.ledger.common.LedgerExceptions.ConflictException;
import com.ledger.common.LedgerExceptions.IdempotencyKeyReusedException;
import com.ledger.common.LedgerExceptions.InsufficientFundsException;
import com.ledger.common.LedgerExceptions.InvalidRequestException;
import com.ledger.common.LedgerExceptions.WebhookAuthenticationException;
import com.ledger.common.LedgerExceptions.LedgerRuleException;
import com.ledger.common.LedgerExceptions.NotFoundException;
import java.net.URI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Maps domain exceptions to RFC 9457 problem details. Bean-validation errors (400) are
 * handled by the inherited {@link ResponseEntityExceptionHandler} methods.
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final String TYPE_BASE = "https://ledger.example/problems/";
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(NotFoundException.class)
    ProblemDetail notFound(NotFoundException ex) {
        return problem(HttpStatus.NOT_FOUND, "not-found", "Resource not found", ex.getMessage());
    }

    @ExceptionHandler(InsufficientFundsException.class)
    ProblemDetail insufficientFunds(InsufficientFundsException ex) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "insufficient-funds", "Insufficient funds", ex.getMessage());
    }

    @ExceptionHandler(LedgerRuleException.class)
    ProblemDetail ledgerRule(LedgerRuleException ex) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "ledger-rule-violation", "Ledger rule violated", ex.getMessage());
    }

    @ExceptionHandler(InvalidRequestException.class)
    ProblemDetail invalidRequest(InvalidRequestException ex) {
        return problem(HttpStatus.BAD_REQUEST, "invalid-request", "Invalid request", ex.getMessage());
    }

    @ExceptionHandler(WebhookAuthenticationException.class)
    ProblemDetail webhookAuth(WebhookAuthenticationException ex) {
        log.warn("Rejected webhook: {}", ex.getMessage());
        // Deliberately vague: don't tell an attacker which check failed.
        return problem(HttpStatus.UNAUTHORIZED, "webhook-unauthorized", "Unauthorized",
                "Webhook signature verification failed.");
    }

    @ExceptionHandler(ConflictException.class)
    ProblemDetail conflict(ConflictException ex) {
        return problem(HttpStatus.CONFLICT, "conflict", "Conflict", ex.getMessage());
    }

    @ExceptionHandler(IdempotencyKeyReusedException.class)
    ProblemDetail idempotencyKeyReused(IdempotencyKeyReusedException ex) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "idempotency-key-reused",
                "Idempotency key reused with a different request", ex.getMessage());
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail integrity(DataIntegrityViolationException ex) {
        // Don't leak SQL details; the database invariants are the last line of defence.
        return problem(HttpStatus.CONFLICT, "integrity-violation", "Data integrity violation",
                "The request violated a database integrity constraint.");
    }

    private static ProblemDetail problem(HttpStatus status, String type, String title, String detail) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setType(URI.create(TYPE_BASE + type));
        pd.setTitle(title);
        String requestId = RequestIdFilter.current();
        if (requestId != null) {
            pd.setProperty("requestId", requestId); // quote it to support; it finds every log line
        }
        return pd;
    }
}
