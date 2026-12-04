package com.ledger.account;

import com.ledger.common.LedgerExceptions.InsufficientFundsException;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "accounts")
public class Account {

    @Id
    private UUID id;

    @Column(name = "owner_name", nullable = false)
    private String ownerName;

    @Enumerated(EnumType.STRING)
    @Column(name = "account_type", nullable = false)
    private AccountType accountType;

    @Column(nullable = false, columnDefinition = "bpchar")
    private String currency;

    @Column(name = "balance_minor_units", nullable = false)
    private long balanceMinorUnits;

    @Column(name = "allow_negative", nullable = false)
    private boolean allowNegative;

    /** Null until persisted, which is also how Spring Data decides the entity is new. */
    @Version
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private OffsetDateTime createdAt;

    protected Account() {
    }

    public Account(String ownerName, AccountType accountType, String currency, boolean allowNegative) {
        this.id = UUID.randomUUID();
        this.ownerName = ownerName;
        this.accountType = accountType;
        this.currency = currency;
        this.allowNegative = allowNegative;
        this.balanceMinorUnits = 0;
        this.createdAt = OffsetDateTime.now();
    }

    /**
     * Applies the net effect of a posting to the cached balance. Must only be called while
     * holding a row lock, in the same DB transaction that inserts the ledger entries.
     */
    void applyNetEffect(long signedDelta) {
        long newBalance = Math.addExact(balanceMinorUnits, signedDelta);
        if (newBalance < 0 && !allowNegative) {
            throw new InsufficientFundsException(
                    "account " + id + " would go negative: balance=" + balanceMinorUnits + " delta=" + signedDelta);
        }
        this.balanceMinorUnits = newBalance;
    }

    public UUID getId() {
        return id;
    }

    public String getOwnerName() {
        return ownerName;
    }

    public AccountType getAccountType() {
        return accountType;
    }

    public String getCurrency() {
        return currency;
    }

    public long getBalanceMinorUnits() {
        return balanceMinorUnits;
    }

    public boolean isAllowNegative() {
        return allowNegative;
    }

    public Long getVersion() {
        return version;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}
