package com.example.banking.service;

import com.example.banking.domain.TransferRequest;
import com.example.banking.exception.AccountNotFoundException;
import com.example.banking.exception.BankingException;
import com.example.banking.repo.AccountRepository;
import com.example.banking.repo.LedgerEntryRepository;
import com.example.banking.repo.TransferRequestRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

/**
 * Owns the idempotency record's lifecycle, separately from the money.
 *
 * Every method here runs in its own {@code REQUIRES_NEW} transaction, and that separation
 * is the design, not an accident:
 *
 * <ul>
 *   <li>{@link #createClaim} must COMMIT BEFORE the movement runs. If the claim shared
 *       the money transaction it would be invisible to everyone else until the money had
 *       already moved -- exactly the window in which a replay needs to see that a request
 *       is in flight.</li>
 *   <li>{@link #markFailed} must run AFTER the money transaction has rolled back. It
 *       cannot ride along with it, because that transaction no longer exists.</li>
 * </ul>
 *
 * The one transition that is NOT here is CLAIMED -> COMPLETED. That belongs to
 * {@link TransferExecutor} and must commit inside the money transaction, so that a
 * completed claim and the ledger entries proving it always appear together. Putting it
 * here, in its own transaction, would recreate the very state this design eliminates:
 * ledger rows present, claim still CLAIMED, indistinguishable from a crash.
 */
@Service
public class IdempotencyClaimService {

    private final TransferRequestRepository transfers;
    private final LedgerEntryRepository ledger;
    private final AccountRepository accounts;

    public IdempotencyClaimService(TransferRequestRepository transfers,
                                   LedgerEntryRepository ledger,
                                   AccountRepository accounts) {
        this.transfers = transfers;
        this.ledger = ledger;
        this.accounts = accounts;
    }

    /**
     * Stakes a new claim on a key, at generation 0.
     *
     * @throws org.springframework.dao.DataIntegrityViolationException if another caller
     *         already holds this key. Not an error condition -- it is how the race is
     *         resolved. {@link TransferService} catches it and re-reads.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ClaimTicket createClaim(MovementCommand command, String requestHash, Instant now) {
        TransferRequest claim = new TransferRequest(
                command.idempotencyKey(),
                command.kind(),
                command.sourceAccountId(),
                command.destinationAccountId(),
                command.amount(),
                currencyOf(command.sourceAccountId()),
                now,
                requestHash,
                command.initiatedByCustomerId());

        // saveAndFlush so the unique violation surfaces here rather than at commit,
        // where it would be harder to attribute to this specific insert.
        transfers.saveAndFlush(claim);
        return new ClaimTicket(claim.getId(), claim.getClaimGeneration());
    }

    /**
     * Resolves a key within the caller's own scope only.
     *
     * A caller can never observe, replay or take over another principal's claim, because
     * the lookup is keyed on both. This is what makes the shared key namespace go away
     * rather than merely become less likely to collide.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<ClaimState> findState(Long initiatedByCustomerId, String idempotencyKey) {
        return transfers.findScopedByIdempotencyKey(initiatedByCustomerId, idempotencyKey)
                .map(t -> new ClaimState(t.getId(), t.getStatus(), t.getClaimedAt(),
                        t.getClaimGeneration(), t.getRequestHash()));
    }

    /** Advisory pre-check so a doomed takeover fails with a clear error instead of spinning. */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public boolean hasLedgerEntries(Long claimId) {
        return ledger.existsByTransferId(claimId);
    }

    /**
     * Attempts to take over a claim whose owner appears dead.
     *
     * @return a ticket at the incremented generation if this caller won, otherwise empty
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<ClaimTicket> takeOverAbandoned(ClaimState state, Instant staleBefore, Instant now) {
        int updated = transfers.takeOverAbandonedClaim(state.id(), state.generation(), staleBefore, now);
        // The increment is exactly +1 and we matched on the old value, so the new
        // generation is known without reading the row back.
        return updated == 1
                ? Optional.of(new ClaimTicket(state.id(), state.generation() + 1))
                : Optional.empty();
    }

    /** Attempts to take over a FAILED record so its key can be retried. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<ClaimTicket> takeOverFailed(ClaimState state, Instant now) {
        int updated = transfers.takeOverFailedClaim(state.id(), state.generation(), now);
        return updated == 1
                ? Optional.of(new ClaimTicket(state.id(), state.generation() + 1))
                : Optional.empty();
    }

    /**
     * Records that the movement was attempted and rejected, releasing the key for a
     * legitimate retry. Fenced: a superseded caller silently affects zero rows rather
     * than stamping FAILED over a claim someone else now owns.
     *
     * Only the problem-type slug is stored. Persisting the exception message would put
     * balances and account ids into a column diagnostics get exported from, and the
     * message is reconstructible from the movement's own fields anyway.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markFailed(ClaimTicket ticket, RuntimeException cause) {
        String code = cause instanceof BankingException banking
                ? banking.getProblemType()
                : "movement-failed";
        transfers.failClaim(ticket.claimId(), ticket.generation(), code);
    }

    private String currencyOf(Long accountId) {
        // Scalar projection, deliberately: see AccountRepository.findCurrencyById. This
        // runs in a different transaction from the one that takes the locks, so it could
        // not poison it -- but keeping the habit means a future refactor that merges the
        // transactions does not silently reintroduce the stale-read bug.
        return accounts.findCurrencyById(accountId)
                .orElseThrow(() -> new AccountNotFoundException(accountId));
    }
}
