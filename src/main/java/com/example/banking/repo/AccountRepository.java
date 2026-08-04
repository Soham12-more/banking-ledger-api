package com.example.banking.repo;

import com.example.banking.domain.Account;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface AccountRepository extends JpaRepository<Account, Long> {

    /**
     * Loads an account under a pessimistic write lock -- Hibernate renders this as
     * {@code SELECT ... FOR UPDATE} on Postgres, so concurrent transactions asking for
     * the same row block until this one commits or rolls back.
     *
     * Callers MUST go through {@link com.example.banking.service.TransferExecutor},
     * which acquires locks in ascending id order. Locking two rows from anywhere else
     * risks reintroducing the deadlock that ordering exists to prevent.
     *
     * No {@code jakarta.persistence.lock.timeout} hint is set on purpose. On Postgres
     * Hibernate can only translate a lock timeout into NOWAIT (or SKIP LOCKED) -- there
     * is no FOR UPDATE WAIT n -- and NOWAIT would make contention fail instantly rather
     * than queue. Under the 50-thread test that would turn a correctness property
     * ("all transfers settle") into a flake. We want callers to block and be served in
     * turn; lock waits are bounded because every locked section is short and
     * deadlock-free by construction.
     *
     * <p><b>Trap -- do not load an Account in this transaction before calling this.</b>
     * If the entity is already in the persistence context, Hibernate still issues the
     * SELECT ... FOR UPDATE, but it returns the <em>already-cached instance</em> and
     * throws away the freshly-read column values. The lock is acquired while the balance
     * you go on to read is stale, which silently reinstates the lost update the lock was
     * supposed to prevent -- and it does so without any error, so only a conservation
     * assertion catches it. This is why {@link #findCurrencyById} exists as a scalar
     * projection instead of a {@code findById} call.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id = :id")
    Optional<Account> findByIdForUpdate(@Param("id") Long id);

    /**
     * Reads just the currency, as a scalar.
     *
     * Deliberately a projection rather than {@code findById(id).getCurrency()}: this
     * returns a String and puts no Account into the persistence context, so it is safe
     * to call before {@link #findByIdForUpdate} without poisoning the locked read. See
     * the trap note above.
     */
    @Query("select a.currency from Account a where a.id = :id")
    Optional<String> findCurrencyById(@Param("id") Long id);

    /**
     * Owning customer id, as a scalar. Backs the {@code @PreAuthorize} ownership check,
     * which runs on every account-scoped request; a projection keeps that check off the
     * persistence context for the same reason {@link #findCurrencyById} is one.
     */
    @Query("select a.customerId from Account a where a.id = :id")
    Optional<Long> findOwnerCustomerId(@Param("id") Long id);

    Optional<Account> findByAccountNumber(String accountNumber);

    List<Account> findByCustomerId(Long customerId);

    /**
     * The reconciliation proof: every account whose materialised balance disagrees with
     * the sum of its ledger entries. A healthy system returns an empty list.
     */
    @Query(value = """
            SELECT a.id             AS accountId,
                   a.account_number AS accountNumber,
                   a.balance        AS materialisedBalance,
                   COALESCE(SUM(CASE WHEN l.direction = 'CREDIT' THEN l.amount
                                     ELSE -l.amount END), 0) AS ledgerBalance
            FROM account a
            LEFT JOIN ledger_entry l ON l.account_id = a.id
            GROUP BY a.id, a.account_number, a.balance
            HAVING a.balance <> COALESCE(SUM(CASE WHEN l.direction = 'CREDIT' THEN l.amount
                                                  ELSE -l.amount END), 0)
            """, nativeQuery = true)
    List<ReconciliationBreak> findReconciliationBreaks();
}
