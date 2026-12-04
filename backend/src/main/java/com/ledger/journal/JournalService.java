package com.ledger.journal;

import com.ledger.account.Account;
import com.ledger.account.AccountRepository;
import com.ledger.account.BalanceUpdater;
import com.ledger.common.LedgerExceptions.LedgerRuleException;
import com.ledger.common.LedgerExceptions.NotFoundException;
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

    public JournalService(AccountRepository accounts, JournalTransactionRepository transactions,
                          LedgerEntryRepository entries, BalanceUpdater balanceUpdater) {
        this.accounts = accounts;
        this.transactions = transactions;
        this.entries = entries;
        this.balanceUpdater = balanceUpdater;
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
                new JournalTransaction(posting.referenceCode(), posting.description(), posting.currency(), null));
        OffsetDateTime now = tx.getCreatedAt();
        List<LedgerEntry> saved = new ArrayList<>();
        for (Posting.Leg leg : posting.legs()) {
            saved.add(entries.save(new LedgerEntry(tx.getId(), leg.accountId(), posting.currency(),
                    leg.direction(), leg.amountMinorUnits(), now)));
        }
        // Flush inside the transaction so constraint errors surface here, not at an arbitrary later point.
        entries.flush();
        return new PostedTransaction(tx, saved);
    }

    @Transactional(readOnly = true)
    public PostedTransaction get(UUID transactionId) {
        JournalTransaction tx = transactions.findById(transactionId)
                .orElseThrow(() -> new NotFoundException("transaction " + transactionId + " not found"));
        return new PostedTransaction(tx, entries.findByTransactionIdOrderByDirectionDescIdAsc(transactionId));
    }
}
