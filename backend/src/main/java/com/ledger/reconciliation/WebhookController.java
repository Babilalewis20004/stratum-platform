package com.ledger.reconciliation;

import com.ledger.common.ApiNullable;
import com.ledger.common.LedgerExceptions.InvalidRequestException;
import com.ledger.reconciliation.ReconciliationTypes.IncomingSettlement;
import com.ledger.reconciliation.ReconciliationTypes.RunSummary;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Bank push notifications. Not authenticated by Spring Security: the HMAC signature over the
 * exact raw body proves the sender, so the body is read as a String and verified BEFORE it
 * is parsed.
 */
@RestController
public class WebhookController {

    public static final String TIMESTAMP_HEADER = "X-Webhook-Timestamp";
    public static final String SIGNATURE_HEADER = "X-Webhook-Signature";

    private final WebhookVerifier verifier;
    private final SettlementImportService imports;
    private final MatchingEngine engine;
    private final JsonMapper json;
    private final Validator validator;

    public WebhookController(WebhookVerifier verifier, SettlementImportService imports, MatchingEngine engine,
                             JsonMapper json, Validator validator) {
        this.verifier = verifier;
        this.imports = imports;
        this.engine = engine;
        this.json = json;
        this.validator = validator;
    }

    public record SettlementNotification(
            @NotBlank @Size(max = 100) String externalReference,
            @Size(max = 64) String ledgerReference,
            @NotNull @Pattern(regexp = "[A-Z]{3}") String currency,
            @NotNull @Positive Long amountMinorUnits,
            @NotNull LocalDate settlementDate) {
    }

    public record WebhookResponse(UUID settlementId, boolean duplicate, @ApiNullable RunSummary matching) {
    }

    @PostMapping(path = "/api/v1/webhooks/settlements/{source}", consumes = "application/json")
    public ResponseEntity<WebhookResponse> receive(@PathVariable String source,
                                                   @RequestHeader(name = TIMESTAMP_HEADER, required = false) String timestamp,
                                                   @RequestHeader(name = SIGNATURE_HEADER, required = false) String signature,
                                                   @RequestBody String rawBody) {
        verifier.verify(source, timestamp, signature, rawBody);

        SettlementNotification n;
        try {
            n = json.readValue(rawBody, SettlementNotification.class);
        } catch (JacksonException e) {
            throw new InvalidRequestException("malformed JSON body");
        }
        Set<ConstraintViolation<SettlementNotification>> violations = validator.validate(n);
        if (!violations.isEmpty()) {
            throw new InvalidRequestException(violations.stream()
                    .map(v -> v.getPropertyPath() + " " + v.getMessage())
                    .sorted()
                    .collect(Collectors.joining("; ")));
        }

        var result = imports.ingestWebhook(source, new IncomingSettlement(n.externalReference(),
                blankToNull(n.ledgerReference()), n.currency(), n.amountMinorUnits(), n.settlementDate()));
        RunSummary matching = result.duplicate() ? null : engine.run();
        // 200 for a re-delivery (sender should stop retrying), 201 for a new settlement.
        return ResponseEntity.status(result.duplicate() ? 200 : 201)
                .body(new WebhookResponse(result.settlementId(), result.duplicate(), matching));
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
