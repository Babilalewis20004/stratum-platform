package com.ledger.journal;

import com.ledger.idempotency.IdempotencyService.Result;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.security.Principal;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class TransferController {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String REPLAYED = "Idempotent-Replayed";

    private final TransferService transfers;
    private final JournalService journal;

    public TransferController(TransferService transfers, JournalService journal) {
        this.transfers = transfers;
        this.journal = journal;
    }

    @PostMapping("/transfers")
    public ResponseEntity<TransactionResponse> transfer(
            @Parameter(description = "Client-generated unique key (e.g. a UUID). Retrying with the same key "
                    + "and body returns the original response instead of posting twice.")
            @RequestHeader(IDEMPOTENCY_KEY) @Size(min = 1, max = 255) String idempotencyKey,
            @Valid @RequestBody TransferRequest req,
            Principal principal) {
        return toResponse(transfers.transfer(principal.getName(), idempotencyKey, req));
    }

    @PostMapping("/transactions/{id}/reversals")
    public ResponseEntity<TransactionResponse> reverse(
            @PathVariable UUID id,
            @RequestHeader(IDEMPOTENCY_KEY) @Size(min = 1, max = 255) String idempotencyKey,
            @Valid @RequestBody(required = false) ReversalRequest req,
            Principal principal) {
        return toResponse(transfers.reverse(principal.getName(), idempotencyKey, id, req));
    }

    @GetMapping("/transactions/{id}")
    public TransactionResponse get(@PathVariable UUID id) {
        return TransactionResponse.from(journal.get(id));
    }

    private static ResponseEntity<TransactionResponse> toResponse(Result<TransactionResponse> result) {
        return ResponseEntity.status(result.status())
                .location(URI.create("/api/v1/transactions/" + result.body().id()))
                .header(REPLAYED, String.valueOf(result.replayed()))
                .body(result.body());
    }
}
