package com.example.banking.repo;

import com.example.banking.domain.LedgerEntry;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.math.BigDecimal;
import java.util.List;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, Long> {

    /** Backs GET /accounts/{id}/statement. Newest first. */
    Page<LedgerEntry> findByAccountIdOrderByIdDesc(Long accountId, Pageable pageable);

    List<LedgerEntry> findByTransferIdOrderByIdAsc(Long transferId);

    /**
     * Whether any money has been posted under a movement.
     *
     * Used as a fast pre-check before attempting a takeover so the caller can fail with a
     * clear conflict instead of spinning through retries. It is NOT the safety mechanism
     * -- that is the NOT EXISTS inside the takeover UPDATE itself, which the database
     * evaluates atomically. This check can go stale between the read and the update; the
     * one in the UPDATE cannot.
     */
    boolean existsByTransferId(Long transferId);

    long countByAccountId(Long accountId);

    @Query("select coalesce(sum(case when l.direction = com.example.banking.domain.EntryDirection.CREDIT "
            + "then l.amount else -l.amount end), 0) from LedgerEntry l where l.accountId = :accountId")
    BigDecimal sumSignedByAccountId(Long accountId);

    /**
     * Whole-ledger integrity: credits and debits must cancel exactly, because every
     * movement writes one of each at the same amount. Any non-zero result means a
     * single-sided posting got in somehow.
     */
    @Query("select coalesce(sum(case when l.direction = com.example.banking.domain.EntryDirection.CREDIT "
            + "then l.amount else -l.amount end), 0) from LedgerEntry l")
    BigDecimal sumSignedAcrossAllAccounts();
}
