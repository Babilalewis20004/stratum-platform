package com.ledger.reconciliation;

import com.ledger.reconciliation.ReconciliationTypes.DiscrepancyReason;
import com.ledger.reconciliation.ReconciliationTypes.MatchMethod;
import com.ledger.reconciliation.ReconciliationTypes.RunSummary;
import com.ledger.reconciliation.ReconciliationTypes.Settlement;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Matches UNMATCHED external settlements to journal transactions in two passes.
 *
 * <ol>
 *   <li><b>Reference pass:</b> the bank echoed our {@code reference_code}. Exactly one available
 *       transaction with the same currency and amount is a match; anything else that clearly
 *       points at a transaction but disagrees becomes a DISCREPANCY with a reason.</li>
 *   <li><b>Amount + date pass</b> (no usable reference): exactly one POSTED, unmatched,
 *       non-reversal transaction with the same currency and amount within the date window is
 *       a match; several is AMBIGUOUS; none leaves the settlement UNMATCHED for a later run,
 *       because the ledger posting may simply not have happened yet.</li>
 * </ol>
 *
 * A transaction's amount is its gross value: the sum of its debit legs.
 *
 * <p>Every writer of {@code matched_transaction_id} (this engine and manual matching) first
 * takes the same transaction-scoped advisory lock, so "is this transaction still available?"
 * cannot race. The UNIQUE constraint on the column is the backstop.
 */
@Service
public class MatchingEngine {

    /** Arbitrary constant identifying "the matching lock" among advisory locks. */
    static final long MATCHING_LOCK = 0x4C45_4447_4552_0001L;

    private static final Logger log = LoggerFactory.getLogger(MatchingEngine.class);

    private final JdbcClient jdbc;
    private final SettlementStore store;
    private final ReconciliationProperties props;

    public MatchingEngine(JdbcClient jdbc, SettlementStore store, ReconciliationProperties props) {
        this.jdbc = jdbc;
        this.store = store;
        this.props = props;
    }

    record Candidate(UUID id, String currency, String status, UUID reversesTransactionId, long amount,
                     boolean alreadyMatched) {

        boolean available() {
            return "POSTED".equals(status) && reversesTransactionId == null && !alreadyMatched;
        }
    }

    @Transactional
    public RunSummary run() {
        acquireMatchingLock(jdbc);
        int byRef = 0;
        int byAmountDate = 0;
        int discrepancies = 0;
        int unmatched = 0;
        List<Settlement> pending = store.unmatched();
        for (Settlement s : pending) {
            switch (matchOne(s)) {
                case MATCHED_BY_REFERENCE -> byRef++;
                case MATCHED_BY_AMOUNT_DATE -> byAmountDate++;
                case DISCREPANCY -> discrepancies++;
                case UNMATCHED, SKIPPED -> unmatched++;
            }
        }
        RunSummary summary = new RunSummary(pending.size(), byRef, byAmountDate, discrepancies, unmatched);
        if (!pending.isEmpty()) {
            log.info("Reconciliation run: {}", summary);
        }
        return summary;
    }

    static void acquireMatchingLock(JdbcClient jdbc) {
        jdbc.sql("select pg_advisory_xact_lock(?)").param(MATCHING_LOCK).query().singleRow();
    }

    private enum Outcome { MATCHED_BY_REFERENCE, MATCHED_BY_AMOUNT_DATE, DISCREPANCY, UNMATCHED, SKIPPED }

    private Outcome matchOne(Settlement s) {
        if (s.ledgerReference() != null && !s.ledgerReference().isBlank()) {
            List<Candidate> byRef = candidatesByReference(s.ledgerReference());
            if (!byRef.isEmpty()) {
                return referencePass(s, byRef);
            }
        }
        return amountDatePass(s);
    }

    private Outcome referencePass(Settlement s, List<Candidate> candidates) {
        List<Candidate> available = candidates.stream().filter(Candidate::available).toList();

        if (available.isEmpty()) {
            Candidate first = candidates.get(0);
            boolean reversed = candidates.stream().anyMatch(c -> "REVERSED".equals(c.status()));
            return flag(s, reversed ? DiscrepancyReason.TRANSACTION_REVERSED : DiscrepancyReason.ALREADY_MATCHED,
                    first.id(), "reference " + s.ledgerReference() + " has no available transaction");
        }

        List<Candidate> exact = available.stream()
                .filter(c -> c.currency().equals(s.currency()) && c.amount() == s.amountMinorUnits())
                .toList();
        if (exact.size() == 1) {
            return store.markMatched(s, exact.get(0).id(), MatchMethod.REFERENCE, SettlementStore.SYSTEM, null)
                    ? Outcome.MATCHED_BY_REFERENCE : Outcome.SKIPPED;
        }
        if (exact.size() > 1) {
            return flag(s, DiscrepancyReason.AMBIGUOUS, null,
                    exact.size() + " transactions with reference " + s.ledgerReference() + " match exactly");
        }
        if (available.size() > 1) {
            return flag(s, DiscrepancyReason.AMBIGUOUS, null,
                    available.size() + " transactions with reference " + s.ledgerReference() + ", none match exactly");
        }
        Candidate only = available.get(0);
        if (!only.currency().equals(s.currency())) {
            return flag(s, DiscrepancyReason.CURRENCY_MISMATCH, only.id(),
                    "bank " + s.currency() + " vs ledger " + only.currency());
        }
        return flag(s, DiscrepancyReason.AMOUNT_MISMATCH, only.id(),
                "bank " + s.amountMinorUnits() + " vs ledger " + only.amount());
    }

    private Outcome amountDatePass(Settlement s) {
        int w = props.dateWindowDays();
        OffsetDateTime from = s.settlementDate().minusDays(w).atStartOfDay().atOffset(ZoneOffset.UTC);
        OffsetDateTime to = s.settlementDate().plusDays(w + 1L).atStartOfDay().atOffset(ZoneOffset.UTC);
        List<UUID> matches = jdbc.sql("""
                        select t.id
                          from journal_transactions t
                         where t.currency = ?
                           and t.status = 'POSTED'
                           and t.reverses_transaction_id is null
                           and t.created_at >= ? and t.created_at < ?
                           and not exists (select 1 from external_settlements m where m.matched_transaction_id = t.id)
                           and (select sum(e.amount_minor_units) from ledger_entries e
                                 where e.transaction_id = t.id and e.direction = 'DEBIT') = ?
                         order by t.created_at, t.id
                         limit 2""")
                .params(s.currency(), from, to, s.amountMinorUnits())
                .query(UUID.class)
                .list();
        if (matches.isEmpty()) {
            return Outcome.UNMATCHED;
        }
        if (matches.size() > 1) {
            return flag(s, DiscrepancyReason.AMBIGUOUS, null,
                    "several transactions of " + s.amountMinorUnits() + " " + s.currency() + " within ±" + w + " days");
        }
        return store.markMatched(s, matches.get(0), MatchMethod.AMOUNT_DATE, SettlementStore.SYSTEM, null)
                ? Outcome.MATCHED_BY_AMOUNT_DATE : Outcome.SKIPPED;
    }

    private Outcome flag(Settlement s, DiscrepancyReason reason, UUID candidate, String detail) {
        return store.markDiscrepancy(s, reason, candidate, detail) ? Outcome.DISCREPANCY : Outcome.SKIPPED;
    }

    private List<Candidate> candidatesByReference(String reference) {
        return jdbc.sql("""
                        select t.id, t.currency, t.status, t.reverses_transaction_id,
                               coalesce((select sum(e.amount_minor_units) from ledger_entries e
                                          where e.transaction_id = t.id and e.direction = 'DEBIT'), 0) as amount,
                               exists (select 1 from external_settlements m
                                        where m.matched_transaction_id = t.id) as already_matched
                          from journal_transactions t
                         where t.reference_code = ?
                         order by t.created_at, t.id""")
                .param(reference)
                .query(Candidate.class)
                .list();
    }

    /** Package-private for {@link ResolutionService}: transaction availability under the matching lock. */
    Candidate candidate(UUID transactionId) {
        return jdbc.sql("""
                        select t.id, t.currency, t.status, t.reverses_transaction_id,
                               coalesce((select sum(e.amount_minor_units) from ledger_entries e
                                          where e.transaction_id = t.id and e.direction = 'DEBIT'), 0) as amount,
                               exists (select 1 from external_settlements m
                                        where m.matched_transaction_id = t.id) as already_matched
                          from journal_transactions t
                         where t.id = ?""")
                .param(transactionId)
                .query(Candidate.class)
                .optional()
                .orElse(null);
    }
}
