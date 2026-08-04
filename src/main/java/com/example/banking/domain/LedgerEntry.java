package com.example.banking.domain;

import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * One side of a movement. Append-only: there is no setter and no update path anywhere
 * in the application. Corrections are made by posting a compensating movement, which
 * is what a real ledger does -- history is never rewritten.
 */
@Entity
@Table(name = "ledger_entry")
public class LedgerEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "transfer_id", nullable = false, updatable = false)
    private Long transferId;

    @Column(name = "account_id", nullable = false, updatable = false)
    private Long accountId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private EntryDirection direction;

    @Column(nullable = false, updatable = false, precision = 19, scale = Account.MONEY_SCALE)
    private BigDecimal amount;

    /** The account's balance immediately after this entry, captured under its row lock. */
    @Column(name = "balance_after", nullable = false, updatable = false,
            precision = 19, scale = Account.MONEY_SCALE)
    private BigDecimal balanceAfter;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    protected LedgerEntry() {
        // for JPA
    }

    public LedgerEntry(Long transferId, Long accountId, EntryDirection direction,
                       BigDecimal amount, BigDecimal balanceAfter) {
        this.transferId = transferId;
        this.accountId = accountId;
        this.direction = direction;
        this.amount = amount.setScale(Account.MONEY_SCALE, java.math.RoundingMode.UNNECESSARY);
        this.balanceAfter = balanceAfter;
    }

    /** Signed contribution of this entry to its account's balance. */
    public BigDecimal signedAmount() {
        return direction == EntryDirection.CREDIT ? amount : amount.negate();
    }

    public Long getId() {
        return id;
    }

    public Long getTransferId() {
        return transferId;
    }

    public Long getAccountId() {
        return accountId;
    }

    public EntryDirection getDirection() {
        return direction;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public BigDecimal getBalanceAfter() {
        return balanceAfter;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
