package com.ledger.journal;

import com.ledger.account.Account;
import com.ledger.account.AccountRepository;
import com.ledger.account.BalanceUpdater;
import com.ledger.account.Direction;
import com.ledger.common.LedgerExceptions.ConflictException;
import com.ledger.common.LedgerExceptions.LedgerRuleException;
import com.ledger.common.LedgerExceptions.NotFoundException;
import com.ledger.outbox.OutboxWriter;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class JournalService {

    private final AccountRepository accounts;
    private final JournalTransactionRepository transactions;
    private final LedgerEntryRepository entries;
    private final BalanceUpdater balanceUpdater;
    private final OutboxWriter outbox;

    public JournalService(AccountRepository accounts, JournalTransactionRepository transactions,
                          LedgerEntryRepository entries, BalanceUpdater balanceUpdater, OutboxWriter outbox) {
        this.accounts = accounts;
        this.transactions = transactions;
        this.entries = entries;
        this.balanceUpdater = balanceUpdater;
        this.outbox = outbox;
    }

    public static final String AGGREGATE = "JournalTransaction";
    public static final String EVENT_POSTED = "journal.transaction.posted";
    public static final String EVENT_REVERSED = "journal.transaction.reversed";

    /** Payload of {@link #EVENT_REVERSED}. */
    public record TransactionReversedEvent(UUID transactionId, UUID reversalTransactionId) {
    }

    public record PostedTransaction(JournalTransaction transaction, List<LedgerEntry> entries) {
    }

    /**
     * Posts a balanced journal transaction atomically:
     * lock involved accounts in deterministic order, check currencies and overdraft rules,
     * append the entries, and update cached balances in the same DB transaction.
     */
    @Transactional
    public PostedTransaction post(Posting posting) {
        return postInternal(posting, null);
    }

    /**
     * Reverses a posted transaction by posting its mirror image (every leg's direction flipped)
     * and marking the original REVERSED. Nothing is updated or deleted in the ledger itself.
     * Fails with insufficient funds if the money has already moved on, exactly as a forward
     * posting would.
     */
    @Transactional
    public PostedTransaction reverse(UUID transactionId, String referenceCode, String description) {
        // Lock first: two concurrent reversals of the same transaction serialize here.
        JournalTransaction original = transactions.lockById(transactionId)
                .orElseThrow(() -> new NotFoundException("transaction " + transactionId + " not found"));
        if (original.getStatus() == TransactionStatus.REVERSED) {
            throw new ConflictException("transaction " + transactionId + " is already reversed");
        }
        if (original.getReversesTransactionId() != null) {
            throw new ConflictException("transaction " + transactionId
                    + " is itself a reversal; post a new transaction instead");
        }

        List<Posting.Leg> mirrored = entries.findByTransactionIdOrderByDirectionDescIdAsc(transactionId).stream()
                .map(e -> new Posting.Leg(e.getAccountId(),
                        e.getDirection() == Direction.DEBIT ? Direction.CREDIT : Direction.DEBIT,
                        e.getAmountMinorUnits()))
                .toList();
        String ref = referenceCode != null ? referenceCode : "REV-" + original.getReferenceCode();
        String desc = description != null ? description : "Reversal of " + transactionId;

        PostedTransaction reversal = postInternal(new Posting(ref, desc, original.getCurrency(), mirrored),
                original.getId());
        original.markReversed();
        outbox.append(AGGREGATE, original.getId(), EVENT_REVERSED,
                new TransactionReversedEvent(original.getId(), reversal.transaction().getId()));
        return reversal;
    }

    private PostedTransaction postInternal(Posting posting, UUID reversesTransactionId) {
        Set<UUID> accountIds = new HashSet<>();
        posting.legs().forEach(leg -> accountIds.add(leg.accountId()));

        Map<UUID, Account> locked = accounts.lockAllByIdInOrder(accountIds).stream()
                .collect(Collectors.toMap(Account::getId, Function.identity()));
        for (UUID id : accountIds) {
            if (!locked.containsKey(id)) {
                throw new NotFoundException("account " + id + " not found");
            }
        }
        for (Account a : locked.values()) {
            if (!a.getCurrency().equals(posting.currency())) {
                throw new LedgerRuleException("account " + a.getId() + " is " + a.getCurrency()
                        + " but posting is " + posting.currency());
            }
        }

        // Net per account first, so a posting with several legs on one account is judged on its total effect.
        Map<UUID, Long> netEffect = new LinkedHashMap<>();
        for (Posting.Leg leg : posting.legs()) {
            Account a = locked.get(leg.accountId());
            long effect = a.getAccountType().signedEffect(leg.direction(), leg.amountMinorUnits());
            netEffect.merge(leg.accountId(), effect, Math::addExact);
        }
        netEffect.forEach((id, delta) -> balanceUpdater.apply(locked.get(id), delta));

        JournalTransaction tx = transactions.save(
                new JournalTransaction(posting.referenceCode(), posting.description(), posting.currency(),
                        reversesTransactionId));
        OffsetDateTime now = tx.getCreatedAt();
        List<LedgerEntry> saved = new ArrayList<>();
        for (Posting.Leg leg : posting.legs()) {
            saved.add(entries.save(new LedgerEntry(tx.getId(), leg.accountId(), posting.currency(),
                    leg.direction(), leg.amountMinorUnits(), now)));
        }
        // Flush inside the transaction so constraint errors surface here, not at an arbitrary later point.
        entries.flush();
        PostedTransaction posted = new PostedTransaction(tx, saved);
        outbox.append(AGGREGATE, tx.getId(), EVENT_POSTED, TransactionResponse.from(posted));
        return posted;
    }

    @Transactional(readOnly = true)
    public PostedTransaction get(UUID transactionId) {
        JournalTransaction tx = transactions.findById(transactionId)
                .orElseThrow(() -> new NotFoundException("transaction " + transactionId + " not found"));
        return new PostedTransaction(tx, entries.findByTransactionIdOrderByDirectionDescIdAsc(transactionId));
    }
}
