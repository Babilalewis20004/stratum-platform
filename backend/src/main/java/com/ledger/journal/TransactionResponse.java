package com.ledger.journal;

import com.ledger.account.Direction;
import com.ledger.common.ApiNullable;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public record TransactionResponse(
        UUID id,
        String referenceCode,
        @ApiNullable String description,
        String currency,
        TransactionStatus status,
        @ApiNullable UUID reversesTransactionId,
        OffsetDateTime createdAt,
        List<EntryResponse> entries) {

    public record EntryResponse(UUID id, UUID accountId, Direction direction, long amountMinorUnits) {
    }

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
