package com.ledger.reconciliation;

import com.ledger.common.LedgerExceptions.ConflictException;
import com.ledger.common.LedgerExceptions.LedgerRuleException;
import com.ledger.common.LedgerExceptions.NotFoundException;
import com.ledger.reconciliation.ReconciliationTypes.MatchMethod;
import com.ledger.reconciliation.ReconciliationTypes.Settlement;
import com.ledger.reconciliation.ReconciliationTypes.SettlementStatus;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Human resolution of the discrepancy queue. Each call carries the {@code version} the
 * reviewer was looking at; if the settlement changed since (another reviewer, or a matching
 * run), the call fails with 409 instead of silently overwriting their decision.
 */
@Service
public class ResolutionService {

    private static final Set<SettlementStatus> OPEN = EnumSet.of(SettlementStatus.UNMATCHED, SettlementStatus.DISCREPANCY);

    private final JdbcClient jdbc;
    private final SettlementStore store;
    private final MatchingEngine engine;

    public ResolutionService(JdbcClient jdbc, SettlementStore store, MatchingEngine engine) {
        this.jdbc = jdbc;
        this.store = store;
        this.engine = engine;
    }

    /**
     * Matches a settlement to a ledger transaction chosen by a reviewer. Currency must agree;
     * an amount difference is allowed only with a note explaining it (e.g. bank fee).
     */
    @Transactional
    public Settlement manualMatch(UUID settlementId, UUID transactionId, long expectedVersion, String note,
                                  String actor) {
        MatchingEngine.acquireMatchingLock(jdbc);
        Settlement s = requireOpen(settlementId, expectedVersion);

        MatchingEngine.Candidate t = engine.candidate(transactionId);
        if (t == null) {
            throw new NotFoundException("transaction " + transactionId + " not found");
        }
        if (!"POSTED".equals(t.status()) || t.reversesTransactionId() != null) {
            throw new LedgerRuleException("only a POSTED, non-reversal transaction can be matched");
        }
        if (t.alreadyMatched()) {
            throw new ConflictException("transaction " + transactionId + " is already matched to another settlement");
        }
        if (!t.currency().equals(s.currency())) {
            throw new LedgerRuleException("currency mismatch: settlement " + s.currency() + ", transaction " + t.currency());
        }
        if (t.amount() != s.amountMinorUnits() && isBlank(note)) {
            throw new LedgerRuleException("amounts differ (settlement " + s.amountMinorUnits() + ", transaction "
                    + t.amount() + "); a note explaining the difference is required");
        }
        if (!store.markMatched(s, transactionId, MatchMethod.MANUAL, actor, blankToNull(note))) {
            throw stale(settlementId);
        }
        return store.get(settlementId);
    }

    /** Closes a settlement that will never match (e.g. a bank error), with a mandatory explanation. */
    @Transactional
    public Settlement writeOff(UUID settlementId, long expectedVersion, String note, String actor) {
        if (isBlank(note)) {
            throw new LedgerRuleException("a note is required to write off a settlement");
        }
        Settlement s = requireOpen(settlementId, expectedVersion);
        if (!store.markWrittenOff(s, actor, note.trim())) {
            throw stale(settlementId);
        }
        return store.get(settlementId);
    }

    private Settlement requireOpen(UUID settlementId, long expectedVersion) {
        Settlement s = store.get(settlementId);
        if (s.version() != expectedVersion) {
            throw stale(settlementId);
        }
        if (!OPEN.contains(s.status())) {
            throw new ConflictException("settlement " + settlementId + " is " + s.status() + " and can't be resolved");
        }
        return s;
    }

    private static ConflictException stale(UUID settlementId) {
        return new ConflictException("settlement " + settlementId + " was modified by someone else; reload and retry");
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String blankToNull(String s) {
        return isBlank(s) ? null : s.trim();
    }
}
