package com.ledger.journal;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.data.domain.Persistable;

@Entity
@Table(name = "journal_transactions")
public class JournalTransaction implements Persistable<UUID> {

    @Id
    private UUID id;

    @Column(name = "reference_code", nullable = false, updatable = false)
    private String referenceCode;

    @Column(updatable = false)
    private String description;

    @Column(nullable = false, updatable = false, columnDefinition = "bpchar")
    private String currency;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private TransactionStatus status;

    @Column(name = "reverses_transaction_id", updatable = false)
    private UUID reversesTransactionId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    @Transient
    private boolean isNew = true;

    protected JournalTransaction() {
    }

    JournalTransaction(String referenceCode, String description, String currency, UUID reversesTransactionId) {
        this.id = UUID.randomUUID();
        this.referenceCode = referenceCode;
        this.description = description;
        this.currency = currency;
        this.status = TransactionStatus.POSTED;
        this.reversesTransactionId = reversesTransactionId;
        this.createdAt = OffsetDateTime.now();
    }

    /** POSTED -> REVERSED is the only state change the database permits. */
    void markReversed() {
        this.status = TransactionStatus.REVERSED;
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public String getReferenceCode() {
        return referenceCode;
    }

    public String getDescription() {
        return description;
    }

    public String getCurrency() {
        return currency;
    }

    public TransactionStatus getStatus() {
        return status;
    }

    public UUID getReversesTransactionId() {
        return reversesTransactionId;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}
