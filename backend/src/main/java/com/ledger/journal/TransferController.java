package com.ledger.journal;

import com.ledger.account.Direction;
import com.ledger.common.LedgerExceptions.LedgerRuleException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class TransferController {

    private final JournalService journal;

    public TransferController(JournalService journal) {
        this.journal = journal;
    }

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

    public record EntryResponse(UUID id, UUID accountId, Direction direction, long amountMinorUnits) {
    }

    public record TransactionResponse(
            UUID id,
            String referenceCode,
            String description,
            String currency,
            TransactionStatus status,
            UUID reversesTransactionId,
            OffsetDateTime createdAt,
            List<EntryResponse> entries) {

        static TransactionResponse from(JournalService.PostedTransaction p) {
            JournalTransaction t = p.transaction();
            return new TransactionResponse(t.getId(), t.getReferenceCode(), t.getDescription(), t.getCurrency(),
                    t.getStatus(), t.getReversesTransactionId(), t.getCreatedAt(),
                    p.entries().stream()
                            .map(e -> new EntryResponse(e.getId(), e.getAccountId(), e.getDirection(),
                                    e.getAmountMinorUnits()))
                            .toList());
        }
    }

    @PostMapping("/transfers")
    public ResponseEntity<TransactionResponse> transfer(@Valid @RequestBody TransferRequest req) {
        if (req.debitAccountId().equals(req.creditAccountId())) {
            throw new LedgerRuleException("debit and credit account must differ");
        }
        Posting posting = new Posting(req.referenceCode(), req.description(), req.currency(), List.of(
                new Posting.Leg(req.debitAccountId(), Direction.DEBIT, req.amountMinorUnits()),
                new Posting.Leg(req.creditAccountId(), Direction.CREDIT, req.amountMinorUnits())));
        TransactionResponse body = TransactionResponse.from(journal.post(posting));
        return ResponseEntity.created(URI.create("/api/v1/transactions/" + body.id())).body(body);
    }

    @GetMapping("/transactions/{id}")
    public TransactionResponse get(@PathVariable UUID id) {
        return TransactionResponse.from(journal.get(id));
    }
}
