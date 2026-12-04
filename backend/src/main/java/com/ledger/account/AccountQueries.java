package com.ledger.account;

import com.ledger.common.ApiNullable;
import com.ledger.common.Cursor;
import com.ledger.common.Page;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read-side listings with keyset pagination, newest first. Each page is
 * {@code WHERE (created_at, id) < cursor ORDER BY created_at DESC, id DESC LIMIT n+1}, which
 * walks the composite index directly, so page 10 000 costs the same as page 1.
 */
@Service
public class AccountQueries {

    private final JdbcClient jdbc;
    private final AccountService accounts;

    public AccountQueries(JdbcClient jdbc, AccountService accounts) {
        this.jdbc = jdbc;
        this.accounts = accounts;
    }

    public record AccountSummary(UUID id, String ownerName, AccountType accountType, String currency,
                                 long balanceMinorUnits, boolean allowNegative, OffsetDateTime createdAt) {
    }

    /**
     * One line of an account's audit trail. {@code signedAmountMinorUnits} is the entry's effect
     * on this account's balance under its normal-balance convention.
     */
    public record StatementLine(UUID entryId, UUID transactionId, String referenceCode, @ApiNullable String description,
                                String transactionStatus, Direction direction, long amountMinorUnits,
                                long signedAmountMinorUnits, OffsetDateTime createdAt) {
    }

    @Transactional(readOnly = true)
    public Page<AccountSummary> list(Cursor before, int limit) {
        String sql = """
                select id, owner_name, account_type, currency, balance_minor_units, allow_negative, created_at
                  from accounts"""
                + (before == null ? "" : " where (created_at, id) < (:beforeTs, :beforeId)")
                + " order by created_at desc, id desc limit :limit";
        var spec = jdbc.sql(sql).param("limit", limit + 1);
        if (before != null) {
            spec = spec.param("beforeTs", before.createdAt()).param("beforeId", before.id());
        }
        return Page.of(spec.query(AccountSummary.class).list(), limit, a -> new Cursor(a.createdAt(), a.id()));
    }

    @Transactional(readOnly = true)
    public Page<StatementLine> entries(UUID accountId, Cursor before, int limit) {
        AccountType type = accounts.get(accountId).getAccountType(); // 404 if unknown
        String sql = """
                select e.id as entry_id, e.transaction_id, t.reference_code, t.description,
                       t.status as transaction_status, e.direction, e.amount_minor_units, e.created_at
                  from ledger_entries e
                  join journal_transactions t on t.id = e.transaction_id
                 where e.account_id = :accountId"""
                + (before == null ? "" : " and (e.created_at, e.id) < (:beforeTs, :beforeId)")
                + " order by e.created_at desc, e.id desc limit :limit";
        var spec = jdbc.sql(sql).param("accountId", accountId).param("limit", limit + 1);
        if (before != null) {
            spec = spec.param("beforeTs", before.createdAt()).param("beforeId", before.id());
        }
        List<StatementLine> rows = spec.query((rs, n) -> {
            Direction d = Direction.valueOf(rs.getString("direction"));
            long amount = rs.getLong("amount_minor_units");
            return new StatementLine(rs.getObject("entry_id", UUID.class), rs.getObject("transaction_id", UUID.class),
                    rs.getString("reference_code"), rs.getString("description"), rs.getString("transaction_status"),
                    d, amount, type.signedEffect(d, amount), rs.getObject("created_at", OffsetDateTime.class));
        }).list();
        return Page.of(rows, limit, l -> new Cursor(l.createdAt(), l.entryId()));
    }
}
