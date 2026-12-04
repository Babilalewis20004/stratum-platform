package com.ledger;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Whole-ledger consistency checks used by integration tests. */
public final class LedgerAuditQueries {

    private LedgerAuditQueries() {
    }

    /** Accounts whose cached balance differs from the signed sum of their ledger entries. */
    public static List<UUID> accountsWithBalanceDrift(JdbcClient jdbc) {
        return jdbc.sql("""
                select a.id
                  from accounts a
                  left join ledger_entries e on e.account_id = a.id
                 group by a.id, a.balance_minor_units, a.account_type
                having a.balance_minor_units <> coalesce(sum(
                         case when (e.direction = 'DEBIT') = (a.account_type in ('ASSET', 'EXPENSE'))
                              then e.amount_minor_units
                              else -e.amount_minor_units end), 0)
                """).query(UUID.class).list();
    }

    /** Total debits minus total credits across the whole ledger; must always be zero. */
    public static long globalImbalance(JdbcClient jdbc) {
        return jdbc.sql("""
                select coalesce(sum(case when direction = 'DEBIT' then amount_minor_units
                                         else -amount_minor_units end), 0)
                  from ledger_entries
                """).query(Long.class).single();
    }
}
