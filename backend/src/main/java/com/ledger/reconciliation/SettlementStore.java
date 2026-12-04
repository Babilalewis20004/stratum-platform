package com.ledger.reconciliation;

import com.ledger.common.Cursor;
import com.ledger.common.LedgerExceptions.NotFoundException;
import com.ledger.common.Page;
import com.ledger.outbox.OutboxWriter;
import com.ledger.reconciliation.ReconciliationTypes.Channel;
import com.ledger.reconciliation.ReconciliationTypes.DiscrepancyReason;
import com.ledger.reconciliation.ReconciliationTypes.ImportResult;
import com.ledger.reconciliation.ReconciliationTypes.IncomingSettlement;
import com.ledger.reconciliation.ReconciliationTypes.MatchMethod;
import com.ledger.reconciliation.ReconciliationTypes.ReconciliationEvent;
import com.ledger.reconciliation.ReconciliationTypes.RowError;
import com.ledger.reconciliation.ReconciliationTypes.Settlement;
import com.ledger.reconciliation.ReconciliationTypes.SettlementStatus;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * SQL access for settlements, imports and the reconciliation audit trail. Every state change
 * is a compare-and-set on {@code version} (optimistic locking): it returns false if someone
 * else changed the row first, and the caller decides whether that is a conflict or a skip.
 */
@Repository
public class SettlementStore {

    static final String AGGREGATE = "Settlement";
    static final String SYSTEM = "system";

    private static final String COLUMNS = """
            id, import_id, source, external_reference, ledger_reference, currency, amount_minor_units,
            settlement_date, status, discrepancy_reason, match_method, matched_transaction_id,
            candidate_transaction_id, resolution_note, resolved_by, resolved_at, version, created_at""";

    private final JdbcClient jdbc;
    private final OutboxWriter outbox;

    public SettlementStore(JdbcClient jdbc, OutboxWriter outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    // --- imports ------------------------------------------------------------------------

    UUID createImport(String source, Channel channel, String fileName, String importedBy) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        insert into settlement_imports (id, source, channel, file_name, imported_by)
                        values (?, ?, ?, ?, ?)""")
                .params(id, source, channel.name(), fileName, importedBy)
                .update();
        return id;
    }

    void finishImport(UUID importId, int total, int accepted, int duplicates, List<RowError> errors) {
        for (RowError e : errors) {
            jdbc.sql("insert into settlement_import_errors (import_id, row_number, message) values (?, ?, ?)")
                    .params(importId, e.row(), truncate(e.message(), 500))
                    .update();
        }
        jdbc.sql("""
                        update settlement_imports
                           set total_rows = ?, accepted_rows = ?, duplicate_rows = ?, rejected_rows = ?
                         where id = ?""")
                .params(total, accepted, duplicates, errors.size(), importId)
                .update();
    }

    public ImportResult getImport(UUID importId) {
        record Row(UUID id, String source, Channel channel, String fileName, String importedBy, int totalRows,
                   int acceptedRows, int duplicateRows, int rejectedRows, java.time.OffsetDateTime createdAt) {
        }
        Row r = jdbc.sql("""
                        select id, source, channel, file_name, imported_by, total_rows, accepted_rows,
                               duplicate_rows, rejected_rows, created_at
                          from settlement_imports where id = ?""")
                .param(importId)
                .query(Row.class)
                .optional()
                .orElseThrow(() -> new NotFoundException("import " + importId + " not found"));
        List<RowError> errors = jdbc.sql("""
                        select row_number as row, message from settlement_import_errors
                         where import_id = ? order by row_number""")
                .param(importId)
                .query(RowError.class)
                .list();
        return new ImportResult(r.id(), r.source(), r.channel(), r.fileName(), r.importedBy(), r.totalRows(),
                r.acceptedRows(), r.duplicateRows(), r.rejectedRows(), r.createdAt(), errors);
    }

    /** Inserts a settlement as UNMATCHED; returns empty if (source, external_reference) already exists. */
    Optional<UUID> insertIfNew(UUID importId, String source, IncomingSettlement s, String actor) {
        UUID id = UUID.randomUUID();
        int inserted = jdbc.sql("""
                        insert into external_settlements
                            (id, import_id, source, external_reference, ledger_reference, currency,
                             amount_minor_units, settlement_date, status)
                        values (?, ?, ?, ?, ?, ?, ?, ?, 'UNMATCHED')
                        on conflict (source, external_reference) do nothing""")
                .params(id, importId, source, s.externalReference(), s.ledgerReference(), s.currency(),
                        s.amountMinorUnits(), s.settlementDate())
                .update();
        if (inserted == 0) {
            return Optional.empty();
        }
        recordEvent(id, "IMPORTED", actor, "import " + importId);
        return Optional.of(id);
    }

    Optional<Settlement> findBySourceAndReference(String source, String externalReference) {
        return jdbc.sql("select " + COLUMNS + " from external_settlements where source = ? and external_reference = ?")
                .params(source, externalReference)
                .query(Settlement.class)
                .optional();
    }

    Set<String> knownCurrencies() {
        return jdbc.sql("select code from currencies").query(String.class).list().stream()
                .map(String::trim).collect(Collectors.toUnmodifiableSet());
    }

    // --- queries ------------------------------------------------------------------------

    public Settlement get(UUID id) {
        return jdbc.sql("select " + COLUMNS + " from external_settlements where id = ?")
                .param(id)
                .query(Settlement.class)
                .optional()
                .orElseThrow(() -> new NotFoundException("settlement " + id + " not found"));
    }

    /** Oldest first: this is a work queue. */
    public Page<Settlement> page(Set<SettlementStatus> statuses, Cursor after, int limit) {
        List<String> statusNames = (statuses.isEmpty() ? Set.of(SettlementStatus.values()) : statuses).stream()
                .map(Enum::name).toList();
        String sql = "select " + COLUMNS + " from external_settlements where status in (:statuses)"
                + (after == null ? "" : " and (created_at, id) > (:afterTs, :afterId)")
                + " order by created_at, id limit :limit";
        var spec = jdbc.sql(sql).param("statuses", statusNames).param("limit", limit + 1);
        if (after != null) {
            spec = spec.param("afterTs", after.createdAt()).param("afterId", after.id());
        }
        List<Settlement> rows = spec.query(Settlement.class).list();
        return Page.of(rows, limit, s -> new Cursor(s.createdAt(), s.id()));
    }

    List<Settlement> unmatched() {
        return jdbc.sql("select " + COLUMNS + " from external_settlements where status = 'UNMATCHED' order by created_at, id")
                .query(Settlement.class)
                .list();
    }

    public List<ReconciliationEvent> events(UUID settlementId) {
        get(settlementId); // 404 if unknown
        return jdbc.sql("""
                        select id, settlement_id, event_type, actor, detail, created_at
                          from reconciliation_events where settlement_id = ? order by created_at, id""")
                .param(settlementId)
                .query(ReconciliationEvent.class)
                .list();
    }

    // --- state transitions (compare-and-set on version) ---------------------------------

    boolean markMatched(Settlement s, UUID transactionId, MatchMethod method, String actor, String note) {
        boolean manual = method == MatchMethod.MANUAL;
        int updated = jdbc.sql("""
                        update external_settlements
                           set status = 'MATCHED', match_method = ?, matched_transaction_id = ?,
                               discrepancy_reason = null, candidate_transaction_id = null,
                               resolution_note = ?, resolved_by = ?, resolved_at = case when ? then now() end,
                               version = version + 1
                         where id = ? and version = ?""")
                .params(method.name(), transactionId, note, manual ? actor : null, manual, s.id(), s.version())
                .update();
        if (updated == 0) {
            return false;
        }
        recordEvent(s.id(), "MATCHED", actor, method + " -> transaction " + transactionId
                + (note == null ? "" : "; note: " + note));
        outbox.append(AGGREGATE, s.id(), "settlement.matched", new SettlementMatchedEvent(s.id(), s.source(),
                s.externalReference(), transactionId, method, s.amountMinorUnits(), s.currency()));
        return true;
    }

    boolean markDiscrepancy(Settlement s, DiscrepancyReason reason, UUID candidateTransactionId, String detail) {
        int updated = jdbc.sql("""
                        update external_settlements
                           set status = 'DISCREPANCY', discrepancy_reason = ?, candidate_transaction_id = ?,
                               version = version + 1
                         where id = ? and version = ?""")
                .params(reason.name(), candidateTransactionId, s.id(), s.version())
                .update();
        if (updated == 0) {
            return false;
        }
        recordEvent(s.id(), "DISCREPANCY_FLAGGED", SYSTEM, reason + ": " + detail);
        outbox.append(AGGREGATE, s.id(), "settlement.discrepancy_flagged",
                new SettlementDiscrepancyEvent(s.id(), s.source(), s.externalReference(), reason, candidateTransactionId));
        return true;
    }

    boolean markWrittenOff(Settlement s, String actor, String note) {
        int updated = jdbc.sql("""
                        update external_settlements
                           set status = 'WRITTEN_OFF', discrepancy_reason = null, resolution_note = ?,
                               resolved_by = ?, resolved_at = now(), version = version + 1
                         where id = ? and version = ?""")
                .params(note, actor, s.id(), s.version())
                .update();
        if (updated == 0) {
            return false;
        }
        recordEvent(s.id(), "WRITTEN_OFF", actor, note);
        outbox.append(AGGREGATE, s.id(), "settlement.written_off",
                new SettlementWrittenOffEvent(s.id(), s.source(), s.externalReference(), actor, note));
        return true;
    }

    private void recordEvent(UUID settlementId, String type, String actor, String detail) {
        jdbc.sql("""
                        insert into reconciliation_events (id, settlement_id, event_type, actor, detail)
                        values (?, ?, ?, ?, ?)""")
                .params(UUID.randomUUID(), settlementId, type, actor, truncate(detail, 1000))
                .update();
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    // --- outbox payloads ----------------------------------------------------------------

    public record SettlementMatchedEvent(UUID settlementId, String source, String externalReference,
                                         UUID transactionId, MatchMethod method, long amountMinorUnits,
                                         String currency) {
    }

    public record SettlementDiscrepancyEvent(UUID settlementId, String source, String externalReference,
                                             DiscrepancyReason reason, UUID candidateTransactionId) {
    }

    public record SettlementWrittenOffEvent(UUID settlementId, String source, String externalReference,
                                            String resolvedBy, String note) {
    }
}
