package com.example.banking.service;

import com.example.banking.domain.*;
import com.example.banking.exception.*;
import com.example.banking.repo.AccountRepository;
import com.example.banking.repo.LedgerEntryRepository;
import com.example.banking.repo.TransferRequestRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * The single place in the application where money moves.
 *
 * Everything in {@link #execute} happens in one transaction: both account balance
 * updates, both ledger entries, and the flip of the idempotency record to COMPLETED.
 * Either all five land or none do. That is what makes "insufficient funds leaves no
 * partial ledger entries" true by construction rather than by cleanup.
 *
 * The idempotency record itself is created earlier and separately, by
 * {@link IdempotencyClaimService} -- see V2__idempotency_claim_status.sql for why.
 */
@Service
public class TransferExecutor {

    private final AccountRepository accounts;
    private final LedgerEntryRepository ledger;
    private final TransferRequestRepository transfers;

    public TransferExecutor(AccountRepository accounts, LedgerEntryRepository ledger,
                            TransferRequestRepository transfers) {
        this.accounts = accounts;
        this.ledger = ledger;
        this.transfers = transfers;
    }

    /**
     * Performs one money movement.
     *
     * <h2>Why pessimistic locking</h2>
     *
     * Both accounts are loaded with {@code @Lock(PESSIMISTIC_WRITE)}, which Hibernate
     * renders as {@code SELECT ... FOR UPDATE}. A concurrent transaction touching the
     * same account blocks at that SELECT until we commit or roll back, so the
     * read-check-write sequence below (read balance, verify funds, write new balance)
     * is atomic with respect to every other transfer.
     *
     * <h3>What would go wrong with optimistic locking</h3>
     *
     * With an {@code @Version} column instead, each transaction would read the balance,
     * compute the new one, and only discover at flush time that someone else had
     * bumped the version -- failing with {@code OptimisticLockException} and rolling
     * back. That is safe (no lost update) but it is the wrong tool here:
     *
     * <ul>
     *   <li><b>Contention is the normal case, not the exception.</b> Optimistic locking
     *       pays off when conflicts are rare, because the happy path costs nothing. Our
     *       workload is the opposite: the ConcurrencyTest fires 50 transfers at the
     *       <em>same two rows</em>, so essentially every transaction conflicts. Nearly
     *       all of them would abort and have to be retried.</li>
     *   <li><b>Retry does not fix it, it just moves the problem.</b> Retrying a
     *       hot-row conflict at high concurrency degrades into a livelock: work is
     *       repeatedly done and thrown away, throughput collapses, and worst-case
     *       latency becomes unbounded because no thread is guaranteed to ever win.
     *       Pessimistic locking instead forms an orderly queue -- each transfer waits
     *       once and then succeeds.</li>
     *   <li><b>Rollback is expensive here.</b> An aborted transfer has already written
     *       a transfer_request row and two ledger rows. Discarding and redoing that is
     *       far more work than waiting a few milliseconds for a lock.</li>
     *   <li><b>Retries interact badly with idempotency.</b> A retried transaction must
     *       reuse its Idempotency-Key, but the key's UNIQUE row was rolled back with it,
     *       so the retry re-inserts -- turning one logical request into repeated
     *       insert/rollback churn on the same index.</li>
     * </ul>
     *
     * Optimistic locking is right for the low-contention parts of the domain (editing a
     * customer's address). It is the wrong default for a hot balance row.
     *
     * <h3>Why the locks are acquired in ascending id order</h3>
     *
     * A transfer touches two rows, so lock ordering matters. If each transaction locked
     * source-then-destination, two opposing transfers would deadlock:
     *
     * <pre>
     *   T1: transfer A -> B     T2: transfer B -> A
     *   T1 locks A              T2 locks B
     *   T1 waits for B  ---------------\
     *                   \---------------- T2 waits for A      (cycle -> deadlock)
     * </pre>
     *
     * Postgres detects the cycle after {@code deadlock_timeout} (1s by default) and
     * kills one transaction with SQLSTATE 40P01. Nothing is corrupted, but a routine
     * pair of transfers becomes a random one-second failure -- exactly what test 2
     * ("opposing-direction transfers complete without deadlock") would catch.
     *
     * Sorting by account id removes the cycle. Both transactions above want A and B, and
     * both now ask for {@code min(A,B)} first. Whoever gets it proceeds to the second
     * lock unobstructed; the other waits for the first lock and never holds a resource
     * the winner needs. A hold-and-wait cycle cannot form when every participant
     * acquires resources in the same total order -- this is the classic resource
     * ordering solution to the dining philosophers problem, and it is why the sort below
     * is load-bearing rather than cosmetic.
     *
     * <p>Note the ordering must be on a stable key. Account id is immutable and unique,
     * so it works; sorting on something mutable like account number or balance would
     * not give a consistent global order.
     */
    @Transactional
    public MovementResult execute(ClaimTicket ticket, MovementCommand command) {
        // Validation has already run in TransferService, before the key was claimed, so
        // an invalid request never burns an idempotency key. Re-asserting the cheap
        // invariants here keeps this method safe to call directly: it is the only door
        // to the money, and a door should not depend on the caller having been careful.
        BigDecimal amount = normaliseAmount(command.amount());
        if (command.sourceAccountId().equals(command.destinationAccountId())) {
            throw new SameAccountTransferException(command.sourceAccountId());
        }

        // The claim row is deliberately NOT loaded as a managed entity. Everything this
        // method needs is either in the command or on the locked accounts, and the one
        // write it makes to that row is the fenced conditional update at the end. Loading
        // it would add a second, unfenced route to the same columns via dirty checking.
        Long claimId = ticket.claimId();

        // --- the ordering rule ---------------------------------------------------
        long lowId = Math.min(command.sourceAccountId(), command.destinationAccountId());
        long highId = Math.max(command.sourceAccountId(), command.destinationAccountId());

        Account lower = lockAccount(lowId);
        Account higher = lockAccount(highId);
        // -------------------------------------------------------------------------

        boolean sourceIsLower = command.sourceAccountId() == lowId;
        Account source = sourceIsLower ? lower : higher;
        Account destination = sourceIsLower ? higher : lower;

        // Fence pre-check. Cheap, advisory, and purely about the quality of the error: a
        // process that has already been superseded would otherwise write its ledger
        // entries and collide with ledger_entry_unique_side, surfacing a duplicate-key
        // error instead of a comprehensible "you were taken over". The authoritative
        // check is the conditional completion update at the end of this method, which is
        // atomic with the commit; this one can go stale the instant it returns.
        if (!transfers.existsByIdAndClaimGeneration(claimId, ticket.generation())) {
            throw new StaleClaimException(claimId, ticket.generation());
        }

        assertOperable(source);
        assertOperable(destination);

        if (!source.getCurrency().equals(destination.getCurrency())) {
            throw new CurrencyMismatchException(source.getCurrency(), destination.getCurrency());
        }

        // Read-check-write, safe only because we hold the write lock on `source`. The
        // balance we just read cannot change under us before we write it back.
        if (!source.canCover(amount)) {
            // Throwing rolls this transaction back, so no ledger entry and no balance
            // change survives. The claim row is NOT rolled back with it -- it was
            // committed separately -- so TransferService marks it FAILED afterwards,
            // which is what releases the key for a legitimate retry.
            throw new InsufficientFundsException(source.getId(), source.getBalance(), amount);
        }

        BigDecimal sourceBalanceAfter = source.post(EntryDirection.DEBIT, amount);
        BigDecimal destinationBalanceAfter = destination.post(EntryDirection.CREDIT, amount);

        // Paired entries -- always both, always equal, always in this transaction.
        ledger.save(new LedgerEntry(claimId, source.getId(),
                EntryDirection.DEBIT, amount, sourceBalanceAfter));
        ledger.save(new LedgerEntry(claimId, destination.getId(),
                EntryDirection.CREDIT, amount, destinationBalanceAfter));

        // --- the fence -----------------------------------------------------------
        //
        // CLAIMED -> COMPLETED, conditional on this caller still holding the generation
        // it acquired. Two things make this the safety mechanism rather than bookkeeping:
        //
        //   1. It runs INSIDE this transaction, so the status flip and the ledger entries
        //      commit together. "CLAIMED with ledger rows present" is therefore
        //      unreachable, which is what lets the takeover path treat the presence of
        //      ledger entries as proof that money already moved.
        //
        //   2. If a takeover has bumped the generation -- because this process was slow
        //      enough to look dead -- this matches zero rows and we throw. The throw
        //      rolls back the balance updates and both ledger entries written above. A
        //      revived process cannot detect its own supersession by looking at a clock;
        //      it finds out here, by being refused.
        //
        // flushAutomatically on the query pushes the balance updates and ledger inserts
        // ahead of this statement, so they are inside the same rollback.
        Instant completedAt = Instant.now();
        int fenced = transfers.completeClaim(claimId, ticket.generation(), completedAt);
        if (fenced != 1) {
            throw new StaleClaimException(claimId, ticket.generation());
        }
        // -------------------------------------------------------------------------

        // `source` and `destination` are managed entities loaded in this transaction, so
        // Hibernate's dirty checking flushes their new balances at commit -- inside the
        // same transaction and still under the same row locks. The locks are released by
        // the commit itself, never before.
        return new MovementResult(
                claimId,
                command.idempotencyKey(),
                command.kind(),
                source.getId(),
                destination.getId(),
                amount,
                source.getCurrency(),
                MovementStatus.COMPLETED,
                sourceBalanceAfter,
                destinationBalanceAfter,
                completedAt,
                false);
    }

    /**
     * Rebuilds the result of an already-committed movement so a replayed
     * Idempotency-Key can be answered without moving money again.
     *
     * Runs in its own read-only transaction. Reads {@code balance_after} off the stored
     * ledger entries rather than the accounts' current balances, so the replay returns
     * what the original call returned even if later transfers have since changed those
     * accounts.
     */
    /**
     * Looked up by claim id rather than by idempotency key.
     *
     * Since keys became per-caller, a key alone no longer identifies a movement -- it
     * needs the scope too. The caller has already resolved the claim within its own scope
     * by the time it gets here, so passing the id both avoids re-deriving the scope and
     * makes it impossible to accidentally read across scopes from this method.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<MovementResult> findCompletedById(Long claimId) {
        return transfers.findById(claimId).map(request -> {
            List<LedgerEntry> entries = ledger.findByTransferIdOrderByIdAsc(request.getId());

            BigDecimal sourceAfter = entries.stream()
                    .filter(e -> e.getDirection() == EntryDirection.DEBIT)
                    .map(LedgerEntry::getBalanceAfter)
                    .findFirst().orElse(null);
            BigDecimal destinationAfter = entries.stream()
                    .filter(e -> e.getDirection() == EntryDirection.CREDIT)
                    .map(LedgerEntry::getBalanceAfter)
                    .findFirst().orElse(null);

            return new MovementResult(
                    request.getId(),
                    request.getIdempotencyKey(),
                    request.getKind(),
                    request.getSourceAccountId(),
                    request.getDestinationAccountId(),
                    request.getAmount(),
                    request.getCurrency(),
                    request.getStatus(),
                    sourceAfter,
                    destinationAfter,
                    request.getCompletedAt(),
                    true);
        });
    }

    private Account lockAccount(long id) {
        return accounts.findByIdForUpdate(id)
                .orElseThrow(() -> new AccountNotFoundException(id));
    }

    private void assertOperable(Account account) {
        if (!account.isOperable()) {
            throw new AccountFrozenException(account.getId(), account.getStatus());
        }
    }

    private BigDecimal normaliseAmount(BigDecimal amount) {
        if (amount == null) {
            throw new InvalidAmountException(null, "amount is required");
        }
        if (amount.signum() <= 0) {
            throw new InvalidAmountException(amount, "must be strictly positive");
        }
        if (amount.scale() > Account.MONEY_SCALE) {
            throw new InvalidAmountException(amount,
                    "at most " + Account.MONEY_SCALE + " decimal places are supported");
        }
        return amount.setScale(Account.MONEY_SCALE, java.math.RoundingMode.UNNECESSARY);
    }
}
