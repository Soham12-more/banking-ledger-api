package com.example.banking.repo;

import com.example.banking.domain.TransferRequest;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Every state transition on a claim is a conditional bulk UPDATE rather than a load,
 * mutate and save.
 *
 * That is not a style preference. Each of these transitions is guarded by a fence -- the
 * claim's generation, and for takeovers the absence of ledger entries -- and a guard is
 * only a guard if the database evaluates it in the same statement that performs the
 * write. Read-check-write in Java would leave a window between the check and the write
 * for a competing takeover to land, which is precisely the race these methods exist to
 * close.
 *
 * All four return an affected-row count, and every caller must check it. Zero means the
 * fence rejected this caller, never that nothing needed doing.
 */
public interface TransferRequestRepository extends JpaRepository<TransferRequest, Long> {

    /**
     * Looks a key up WITHIN a caller's scope.
     *
     * The null branch is not decoration. A derived query with a null parameter renders
     * {@code = null}, which is never true in SQL, so system-initiated claims would never
     * be found and every replay of one would try to insert again. The explicit
     * {@code is null} test mirrors the UNIQUE NULLS NOT DISTINCT constraint backing this
     * lookup, so the read and the constraint agree on what "same scope" means.
     */
    @Query("""
            select t from TransferRequest t
             where t.idempotencyKey = :idempotencyKey
               and ((:customerId is null and t.initiatedByCustomerId is null)
                     or t.initiatedByCustomerId = :customerId)
            """)
    Optional<TransferRequest> findScopedByIdempotencyKey(@Param("customerId") Long customerId,
                                                         @Param("idempotencyKey") String idempotencyKey);

    /** Audit access path: every movement a given principal initiated. */
    List<TransferRequest> findByInitiatedByCustomerIdOrderByIdDesc(Long initiatedByCustomerId);

    /**
     * Whether a claim is still held at a given generation.
     *
     * Advisory only -- it can go stale the instant it returns. It exists so a superseded
     * process fails with a clear StaleClaimException before writing ledger entries,
     * rather than discovering the problem by colliding with
     * {@code ledger_entry_unique_side} and surfacing a raw duplicate-key error. The
     * authoritative fence is the {@code claimGeneration} predicate inside
     * {@link #completeClaim}, which is evaluated atomically with the write.
     */
    boolean existsByIdAndClaimGeneration(Long id, long claimGeneration);

    /**
     * CLAIMED -> COMPLETED, fenced on the generation the caller acquired.
     *
     * Called from inside the money transaction, so it commits atomically with the ledger
     * entries and balance updates. A superseded caller matches zero rows; the executor
     * turns that into a StaleClaimException, which rolls the whole transaction back and
     * discards ledger writes that would otherwise have been a duplicate transfer.
     *
     * {@code flushAutomatically} pushes the pending balance updates and ledger inserts to
     * the database before this statement runs, so they are subject to the same rollback.
     * {@code clearAutomatically} is deliberately NOT set: clearing would detach the
     * managed Account entities mid-transaction.
     */
    @Modifying(flushAutomatically = true)
    @Query("""
            update TransferRequest t
               set t.status = com.example.banking.domain.MovementStatus.COMPLETED,
                   t.completedAt = :now,
                   t.failureCode = null
             where t.id = :id
               and t.claimGeneration = :generation
               and t.status = com.example.banking.domain.MovementStatus.CLAIMED
            """)
    int completeClaim(@Param("id") Long id,
                      @Param("generation") long generation,
                      @Param("now") Instant now);

    /**
     * CLAIMED -> FAILED, fenced on generation.
     *
     * Runs in its own transaction after the money transaction has rolled back. The fence
     * matters here too: without it, a superseded process reporting its own failure would
     * stamp FAILED over a claim now owned -- and possibly already completed -- by someone
     * else, releasing a key that is not free.
     */
    @Modifying
    @Query("""
            update TransferRequest t
               set t.status = com.example.banking.domain.MovementStatus.FAILED,
                   t.completedAt = null,
                   t.failureCode = :failureCode
             where t.id = :id
               and t.claimGeneration = :generation
               and t.status = com.example.banking.domain.MovementStatus.CLAIMED
            """)
    int failClaim(@Param("id") Long id,
                  @Param("generation") long generation,
                  @Param("failureCode") String failureCode);

    /**
     * Takes over a claim whose owner appears to have died: still CLAIMED, staked before
     * {@code staleBefore}, and -- the condition that makes this safe rather than merely
     * plausible -- with no ledger entries against it.
     *
     * The NOT EXISTS is what turns "the clock says it is old" into "the database says no
     * money moved". Time alone cannot distinguish a dead process from a slow one, so on
     * its own it would license taking a claim away from a process that is about to
     * commit. Combined with the generation fence on the completion side, a slow process
     * that is superseded here is guaranteed to fail rather than double-spend.
     *
     * @return 1 if this caller won the takeover, 0 if it did not
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update TransferRequest t
               set t.status = com.example.banking.domain.MovementStatus.CLAIMED,
                   t.claimedAt = :now,
                   t.completedAt = null,
                   t.failureCode = null,
                   t.claimGeneration = t.claimGeneration + 1
             where t.id = :id
               and t.claimGeneration = :generation
               and t.status = com.example.banking.domain.MovementStatus.CLAIMED
               and t.claimedAt < :staleBefore
               and not exists (select l from LedgerEntry l where l.transferId = t.id)
            """)
    int takeOverAbandonedClaim(@Param("id") Long id,
                               @Param("generation") long generation,
                               @Param("staleBefore") Instant staleBefore,
                               @Param("now") Instant now);

    /**
     * Takes over a FAILED record so the key can be retried.
     *
     * No staleness check -- a FAILED record has no owner by definition. The NOT EXISTS
     * still applies: a FAILED record should never have ledger entries, and if one somehow
     * does then money moved and it must not move again.
     *
     * @return 1 if this caller won the takeover, 0 if it did not
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update TransferRequest t
               set t.status = com.example.banking.domain.MovementStatus.CLAIMED,
                   t.claimedAt = :now,
                   t.completedAt = null,
                   t.failureCode = null,
                   t.claimGeneration = t.claimGeneration + 1
             where t.id = :id
               and t.claimGeneration = :generation
               and t.status = com.example.banking.domain.MovementStatus.FAILED
               and not exists (select l from LedgerEntry l where l.transferId = t.id)
            """)
    int takeOverFailedClaim(@Param("id") Long id,
                            @Param("generation") long generation,
                            @Param("now") Instant now);
}
