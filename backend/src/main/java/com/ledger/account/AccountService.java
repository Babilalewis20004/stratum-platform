package com.ledger.account;

import com.ledger.common.LedgerExceptions.LedgerRuleException;
import com.ledger.common.LedgerExceptions.NotFoundException;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {

    private final AccountRepository accounts;
    private final JdbcClient jdbc;

    public AccountService(AccountRepository accounts, JdbcClient jdbc) {
        this.accounts = accounts;
        this.jdbc = jdbc;
    }

    @Transactional
    public Account create(String ownerName, AccountType type, String currency, boolean allowNegative) {
        boolean known = jdbc.sql("select exists(select 1 from currencies where code = ?)")
                .param(currency)
                .query(Boolean.class)
                .single();
        if (!known) {
            throw new LedgerRuleException("unsupported currency: " + currency);
        }
        return accounts.save(new Account(ownerName, type, currency, allowNegative));
    }

    @Transactional(readOnly = true)
    public Account get(UUID id) {
        return accounts.findById(id).orElseThrow(() -> new NotFoundException("account " + id + " not found"));
    }
}
