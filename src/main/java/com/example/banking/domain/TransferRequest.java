package com.example.banking.domain;

import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * The parent of every money movement: transfers, deposits and withdrawals alike.
 *
 * Deposits and withdrawals are modelled as transfers against a SYSTEM account rather
 * than as one-sided postings. That keeps double entry unconditional -- there is no
 * code path anywhere that writes a single ledger row -- and it means reconciliation
 * needs no special cases.
 */
@Entity
@Table(name = "transfer_request")
public class TransferRequest {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * Client-supplied Idempotency-Key, backed by a UNIQUE index in the schema.
     * See TransferService for how the constraint violation is turned into a replay.
     */
    @Column(name = "idempotency_key", nullable = false, unique = true, updatable = false)
    private String idempotencyKey;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private MovementKind kind;

    @Column(name = "source_account_id", nullable = false, updatable = false)
    private Long sourceAccountId;

    @Column(name = "destination_account_id", nullable = false, updatable = false)
    private Long destinationAccountId;

    @Column(nullable = false, updatable = false, precision = 19, scale = Account.MONEY_SCALE)
    private BigDecimal amount;

    @Column(nullable = false, updatable = false, columnDefinition = "bpchar(3)")
    private String currency;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private MovementStatus status;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    /** When the CURRENT claim was staked; refreshed when an abandoned claim is taken over. */
    @Column(name = "claimed_at", nullable = false)
    private Instant claimedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    /** Problem-type slug of whatever rejected the movement. Diagnostic only. */
    @Column(name = "failure_code")
    private String failureCode;

    /**
     * Fence token. Incremented by every takeover; the executor may only complete a claim
     * at the generation it was handed. See V3__claim_fence_and_payload_hash.sql.
     */
    @Column(name = "claim_generation", nullable = false)
    private long claimGeneration;

    /** SHA-256 of the canonical request payload, for replay verification. */
    @Column(name = "request_hash", nullable = false, updatable = false)
    private String requestHash;

    /**
     * The principal that initiated this movement, taken from the authenticated token and
     * never from client input. NULL means system-initiated.
     *
     * Serves double duty as the audit trail ("which teller moved this money") and as the
     * idempotency key's scope -- see V5__scope_idempotency_per_caller.sql.
     */
    @Column(name = "initiated_by_customer_id", updatable = false)
    private Long initiatedByCustomerId;

    protected TransferRequest() {
        // for JPA
    }

    /**
     * Creates a record in the CLAIMED state. It is committed before the money moves, so
     * that a concurrent replay can see that a request is in flight rather than finding
     * nothing and starting a second one.
     */
    public TransferRequest(String idempotencyKey, MovementKind kind, Long sourceAccountId,
                           Long destinationAccountId, BigDecimal amount, String currency,
                           Instant claimedAt, String requestHash, Long initiatedByCustomerId) {
        this.initiatedByCustomerId = initiatedByCustomerId;
        this.idempotencyKey = idempotencyKey;
        this.kind = kind;
        this.sourceAccountId = sourceAccountId;
        this.destinationAccountId = destinationAccountId;
        this.amount = amount.setScale(Account.MONEY_SCALE, java.math.RoundingMode.UNNECESSARY);
        this.currency = currency;
        this.status = MovementStatus.CLAIMED;
        this.claimedAt = claimedAt;
        this.requestHash = requestHash;
        this.claimGeneration = 0L;
    }

    /*
     * NOTE: there are deliberately no markCompleted / markFailed mutators any more.
     *
     * Both transitions are now fenced -- they may only be applied by a caller still
     * holding the claim's current generation -- and a fence has to be evaluated by the
     * database in the same statement that performs the write, or it is not a fence at
     * all. Loading the entity, checking the generation in Java, and then saving would
     * leave a window between the check and the write for a takeover to slip through.
     *
     * The transitions therefore live in TransferRequestRepository as conditional bulk
     * updates. Leaving setters here as a second, unfenced path to the same columns would
     * be an invitation to reintroduce exactly the race this design closes.
     */

    public Long getId() {
        return id;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public MovementKind getKind() {
        return kind;
    }

    public Long getSourceAccountId() {
        return sourceAccountId;
    }

    public Long getDestinationAccountId() {
        return destinationAccountId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    public MovementStatus getStatus() {
        return status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getClaimedAt() {
        return claimedAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public String getFailureCode() {
        return failureCode;
    }

    public long getClaimGeneration() {
        return claimGeneration;
    }

    public String getRequestHash() {
        return requestHash;
    }

    public Long getInitiatedByCustomerId() {
        return initiatedByCustomerId;
    }
}
