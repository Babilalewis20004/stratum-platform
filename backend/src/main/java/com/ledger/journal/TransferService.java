package com.ledger.journal;

import com.ledger.account.Direction;
import com.ledger.common.LedgerExceptions.LedgerRuleException;
import com.ledger.idempotency.IdempotencyService;
import com.ledger.idempotency.IdempotencyService.Outcome;
import com.ledger.idempotency.IdempotencyService.Result;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Application service for money-moving commands. Each method runs the idempotency claim and
 * the ledger posting in ONE database transaction.
 */
@Service
public class TransferService {

    private static final int CREATED = 201;

    private final JournalService journal;
    private final IdempotencyService idempotency;

    public TransferService(JournalService journal, IdempotencyService idempotency) {
        this.journal = journal;
        this.idempotency = idempotency;
    }

    @Transactional
    public Result<TransactionResponse> transfer(String clientId, String idempotencyKey, TransferRequest req) {
        if (req.debitAccountId().equals(req.creditAccountId())) {
            throw new LedgerRuleException("debit and credit account must differ");
        }
        String canonical = IdempotencyService.canonical("transfer", req.debitAccountId(), req.creditAccountId(),
                req.amountMinorUnits(), req.currency(), req.referenceCode(), req.description());

        return idempotency.execute(clientId, idempotencyKey, canonical, TransactionResponse.class, () -> {
            var posted = journal.post(new Posting(req.referenceCode(), req.description(), req.currency(), List.of(
                    new Posting.Leg(req.debitAccountId(), Direction.DEBIT, req.amountMinorUnits()),
                    new Posting.Leg(req.creditAccountId(), Direction.CREDIT, req.amountMinorUnits()))));
            return new Outcome<>(TransactionResponse.from(posted), CREATED, posted.transaction().getId());
        });
    }

    @Transactional
    public Result<TransactionResponse> reverse(String clientId, String idempotencyKey, UUID transactionId,
                                               ReversalRequest req) {
        String ref = req == null ? null : req.referenceCode();
        String desc = req == null ? null : req.description();
        String canonical = IdempotencyService.canonical("reverse", transactionId, ref, desc);

        return idempotency.execute(clientId, idempotencyKey, canonical, TransactionResponse.class, () -> {
            var reversal = journal.reverse(transactionId, ref, desc);
            return new Outcome<>(TransactionResponse.from(reversal), CREATED, reversal.transaction().getId());
        });
    }
}
