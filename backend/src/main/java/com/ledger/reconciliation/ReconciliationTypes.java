package com.ledger.reconciliation;

import com.ledger.common.ApiNullable;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Value types shared across the reconciliation package. */
public final class ReconciliationTypes {

    private ReconciliationTypes() {
    }

    public enum SettlementStatus { UNMATCHED, MATCHED, DISCREPANCY, WRITTEN_OFF }

    public enum DiscrepancyReason { AMOUNT_MISMATCH, CURRENCY_MISMATCH, TRANSACTION_REVERSED, ALREADY_MATCHED, AMBIGUOUS }

    public enum MatchMethod { REFERENCE, AMOUNT_DATE, MANUAL }

    public enum Channel { CSV, WEBHOOK }

    /** A settlement as stored. {@code version} must be echoed back on resolution requests. */
    public record Settlement(
            UUID id,
            UUID importId,
            String source,
            String externalReference,
            @ApiNullable String ledgerReference,
            String currency,
            long amountMinorUnits,
            LocalDate settlementDate,
            SettlementStatus status,
            @ApiNullable DiscrepancyReason discrepancyReason,
            @ApiNullable MatchMethod matchMethod,
            @ApiNullable UUID matchedTransactionId,
            @ApiNullable UUID candidateTransactionId,
            @ApiNullable String resolutionNote,
            @ApiNullable String resolvedBy,
            @ApiNullable OffsetDateTime resolvedAt,
            long version,
            OffsetDateTime createdAt) {
    }

    /** One settlement line as received from a bank, before it is stored. */
    public record IncomingSettlement(String externalReference, String ledgerReference, String currency,
                                     long amountMinorUnits, LocalDate settlementDate) {
    }

    public record RowError(int row, String message) {
    }

    public record ImportResult(UUID importId, String source, Channel channel, @ApiNullable String fileName,
                               String importedBy,
                               int totalRows, int acceptedRows, int duplicateRows, int rejectedRows,
                               OffsetDateTime createdAt, List<RowError> errors) {
    }

    public record RunSummary(int examined, int matchedByReference, int matchedByAmountDate, int discrepancies,
                             int stillUnmatched) {
    }

    public record ReconciliationEvent(UUID id, UUID settlementId, String eventType, String actor,
                                      @ApiNullable String detail,
                                      OffsetDateTime createdAt) {
    }
}
