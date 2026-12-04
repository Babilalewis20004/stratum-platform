package com.ledger.account;

import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AccountRepository extends JpaRepository<Account, UUID> {

    /**
     * Locks the given accounts with SELECT ... ORDER BY id FOR UPDATE. Postgres acquires row
     * locks in output order, so every caller locks in the same global order, which prevents
     * deadlocks between concurrent postings that touch overlapping accounts.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id in :ids order by a.id")
    List<Account> lockAllByIdInOrder(@Param("ids") Collection<UUID> ids);
}
