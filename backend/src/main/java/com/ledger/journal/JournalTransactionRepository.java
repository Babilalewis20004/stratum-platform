package com.ledger.journal;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface JournalTransactionRepository extends JpaRepository<JournalTransaction, UUID> {

    /** Row-locks a transaction so concurrent reversal attempts are serialized. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from JournalTransaction t where t.id = :id")
    Optional<JournalTransaction> lockById(@Param("id") UUID id);
}
