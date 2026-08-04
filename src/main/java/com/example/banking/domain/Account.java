package com.example.banking.domain;

import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.Instant;

@Entity
@Table(name = "account")
public class Account {

    /** Every monetary value in the system carries exactly this scale. */
    public static final int MONEY_SCALE = 4;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "account_number", nullable = false, unique = true, updatable = false)
    private String accountNumber;

    /**
     * Deliberately a plain FK rather than a {@code @ManyToOne} association.
     *
     * The transfer path loads accounts under a pessimistic lock and touches nothing
     * else; mapping an association here would tempt Hibernate into loading the owning
     * Customer inside the locked window, lengthening the time the row lock is held for
     * no benefit. Ownership checks (Phase 2) only ever need the id.
     */
    @Column(name = "customer_id", nullable = false, updatable = false)
    private Long customerId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private AccountKind kind;

    @Column(nullable = false, updatable = false, columnDefinition = "bpchar(3)")
    private String currency;

    /**
     * Materialised balance. NOT the source of truth -- the ledger is. This column
     * exists so that a balance read is one indexed row fetch instead of an aggregate
     * over every entry the account has ever had.
     *
     * The invariant that makes it safe: it is only ever mutated by
     * {@link #post(EntryDirection, BigDecimal)}, which is only ever called from inside
     * the same transaction (and under the same row lock) that writes the paired ledger
     * rows. Balance and ledger therefore commit or roll back together, and
     * AccountRepository.findReconciliationBreaks() can prove it after the fact.
     */
    @Column(nullable = false, precision = 19, scale = MONEY_SCALE)
    private BigDecimal balance;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private AccountStatus status;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    /*
     * NOTE: there is deliberately no @Version column.
     *
     * @Version would layer optimistic locking on top of the pessimistic locking the
     * transfer path already uses. That is not merely redundant, it is harmful: a
     * transaction that has already won a SELECT ... FOR UPDATE could still fail at
     * flush time with an OptimisticLockException because some earlier, already
     * committed transaction bumped the version. The lock we hold is the stronger
     * guarantee; adding a weaker one on top only adds spurious failures.
     */

    protected Account() {
        // for JPA
    }

    public Account(String accountNumber, Long customerId, AccountKind kind,
                   String currency, BigDecimal openingBalance) {
        this.accountNumber = accountNumber;
        this.customerId = customerId;
        this.kind = kind;
        this.currency = currency;
        this.balance = openingBalance.setScale(MONEY_SCALE, java.math.RoundingMode.UNNECESSARY);
        this.status = AccountStatus.ACTIVE;
    }

    /**
     * Applies one side of a movement to the materialised balance and returns the new
     * value, which the caller records as {@code LedgerEntry.balanceAfter}.
     *
     * Callers must already hold the pessimistic write lock on this row. Nothing here
     * enforces that -- it cannot, from inside the entity -- so the single choke point
     * for money movement is TransferExecutor, which does.
     */
    public BigDecimal post(EntryDirection direction, BigDecimal amount) {
        BigDecimal updated = direction.applyTo(balance, amount);
        this.balance = updated.setScale(MONEY_SCALE, java.math.RoundingMode.UNNECESSARY);
        return this.balance;
    }

    public boolean canCover(BigDecimal amount) {
        // SYSTEM accounts are the bank's own side of a deposit and are expected to run
        // negative; only customer accounts are constrained by their balance.
        return kind == AccountKind.SYSTEM || balance.compareTo(amount) >= 0;
    }

    public boolean isOperable() {
        return status == AccountStatus.ACTIVE;
    }

    public Long getId() {
        return id;
    }

    public String getAccountNumber() {
        return accountNumber;
    }

    public Long getCustomerId() {
        return customerId;
    }

    public AccountKind getKind() {
        return kind;
    }

    public String getCurrency() {
        return currency;
    }

    public BigDecimal getBalance() {
        return balance;
    }

    public AccountStatus getStatus() {
        return status;
    }

    public void setStatus(AccountStatus status) {
        this.status = status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
