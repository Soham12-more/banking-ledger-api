package com.example.banking;

import com.example.banking.domain.Account;
import com.example.banking.domain.MovementKind;
import com.example.banking.domain.MovementStatus;
import com.example.banking.domain.TransferRequest;
import com.example.banking.exception.IdempotencyConflictException;
import com.example.banking.exception.StaleClaimException;
import com.example.banking.repo.TransferRequestRepository;
import com.example.banking.service.ClaimTicket;
import com.example.banking.service.MovementCommand;
import com.example.banking.service.RequestFingerprint;
import com.example.banking.service.TransferExecutor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 2, step 0.5: the takeover hole.
 *
 * V2 decided takeover eligibility on a clock alone. A clock cannot distinguish a dead
 * process from a slow one, so a process that stalled past the timeout -- long GC pause,
 * stalled socket, long lock wait -- could have its claim taken over and executed by
 * someone else, then wake up and commit its own copy of the transfer. Two COMPLETED
 * movements, both internally consistent, both reconciling, and the idempotency key that
 * was supposed to prevent exactly this having prevented nothing.
 *
 * These tests drive that scenario directly rather than trying to provoke it with timing.
 */
class ClaimFenceTest extends AbstractIntegrationTest {

    @Autowired
    private TransferExecutor transferExecutor;

    @Autowired
    private TransferRequestRepository transferRequests;

    /**
     * The fence in isolation.
     *
     * The claim is taken over but NOT executed, so nothing else stands between the
     * revived owner and a committed duplicate: no ledger rows exist to collide with, and
     * the record is still CLAIMED. The only thing that stops it is the generation, which
     * is the point of this test -- the end-to-end version below is also protected by the
     * ledger's uniqueness constraint, so it cannot tell us whether the fence works.
     *
     * This is the scenario that occurs for real when a takeover executes and FAILS: the
     * record goes back to a non-CLAIMED state with no ledger rows, and without the fence
     * the revived original would flip it to COMPLETED and commit a transfer that the new
     * owner had already reported as failed.
     */
    @Test
    @DisplayName("The generation fence alone rejects a superseded owner")
    void fenceAloneRejectsSupersededOwner() {
        Account source = accountWithBalance(money("1000.0000"));
        Account destination = accountWithBalance(money("0.0000"));
        String key = "fence-only";
        BigDecimal amount = money("250.0000");

        MovementCommand command = new MovementCommand(
                key, MovementKind.TRANSFER, source.getId(), destination.getId(), amount, null);

        Long claimId = seedAbandonedClaim(command);
        ClaimTicket originalTicket = new ClaimTicket(claimId, 0L);

        // Someone takes the claim over but does not execute it. Generation -> 1.
        int takenOver = inTransaction(() -> transferRequests.takeOverAbandonedClaim(
                claimId, 0L, java.time.Instant.now(), java.time.Instant.now()));
        assertThat(takenOver).isEqualTo(1);
        assertThat(generationOf(key)).isEqualTo(1L);

        // The original revives holding generation 0. Nothing but the fence is in its way.
        assertThatThrownBy(() -> transferExecutor.execute(originalTicket, command))
                .isInstanceOf(StaleClaimException.class);

        assertThat(ledgerRepository.findByTransferIdOrderByIdAsc(claimId))
                .as("the superseded attempt wrote no ledger entries")
                .isEmpty();
        assertThat(balanceOf(source.getId()))
                .as("no money moved")
                .isEqualByComparingTo(money("1000.0000"));
        assertThat(statusOf(key))
                .as("the record is still the new owner's to complete")
                .isEqualTo(MovementStatus.CLAIMED);
    }

    /**
     * The full scenario end to end: takeover, execution, then the original revives.
     *
     * Two independent guards cover this one -- the generation fence, and the ledger's
     * UNIQUE(transfer_id, account_id, direction), since a takeover reuses the same claim
     * id and therefore the same transfer_id. The fence pre-check fires first and produces
     * the comprehensible error; the uniqueness constraint would catch it regardless.
     */
    @Test
    @DisplayName("A superseded owner is refused after a takeover completed the transfer")
    void supersededOwnerCannotCompleteAfterTakeover() {
        Account source = accountWithBalance(money("1000.0000"));
        Account destination = accountWithBalance(money("0.0000"));
        String key = "superseded-key";
        BigDecimal amount = money("250.0000");

        MovementCommand command = new MovementCommand(
                key, MovementKind.TRANSFER, source.getId(), destination.getId(), amount, null);

        // The original owner claims the key at generation 0, then stalls.
        Long claimId = seedAbandonedClaim(command);
        ClaimTicket originalTicket = new ClaimTicket(claimId, 0L);

        // A replay observes the abandoned claim, takes it over (generation -> 1) and
        // completes the transfer.
        transferService.transferAsSystem(key, source.getId(), destination.getId(), amount);

        assertThat(balanceOf(source.getId())).isEqualByComparingTo(money("750.0000"));
        assertThat(generationOf(key)).isEqualTo(1L);

        // Now the original process revives and tries to finish, still holding generation 0.
        assertThatThrownBy(() -> transferExecutor.execute(originalTicket, command))
                .isInstanceOf(StaleClaimException.class);

        // Money moved once. The rolled-back attempt left nothing behind.
        assertThat(balanceOf(source.getId()))
                .as("the superseded attempt did not move money a second time")
                .isEqualByComparingTo(money("750.0000"));
        assertThat(balanceOf(destination.getId())).isEqualByComparingTo(money("250.0000"));

        assertThat(transferRequests.count())
                .as("exactly one movement exists for this key, plus the seeding deposit")
                .isEqualTo(2L);
        assertThat(ledgerRepository.findByTransferIdOrderByIdAsc(claimId))
                .as("one debit and one credit, not two of each")
                .hasSize(2);
        assertThat(statusOf(key)).isEqualTo(MovementStatus.COMPLETED);

        assertLedgerReconciles();
    }

    /**
     * The state that a pure time check would mishandle: a claim whose owner died AFTER
     * writing ledger entries but BEFORE flipping the status.
     *
     * This state is unreachable in normal operation -- the two happen in one transaction
     * -- so it has to be manufactured. The point of the NOT EXISTS guard is that if it
     * ever DOES occur, takeover refuses rather than replaying a transfer on top of money
     * that already moved. Refusing and surfacing a conflict is the correct failure: money
     * moved, the bookkeeping is wrong, and a human should look.
     */
    @Test
    @DisplayName("Takeover is refused when ledger entries already exist for the claim")
    void takeoverRefusedWhenMoneyAlreadyMoved() {
        Account source = accountWithBalance(money("1000.0000"));
        Account destination = accountWithBalance(money("0.0000"));
        String key = "crashed-mid-commit";
        BigDecimal amount = money("400.0000");

        MovementCommand command = new MovementCommand(
                key, MovementKind.TRANSFER, source.getId(), destination.getId(), amount, null);

        Long claimId = seedAbandonedClaim(command);
        // Simulate the crash: entries written and balances moved, status never flipped.
        postLedgerEntriesByHand(claimId, source.getId(), destination.getId(), amount);

        long ledgerBefore = ledgerRepository.count();

        assertThatThrownBy(() -> transferService.transferAsSystem(
                key, source.getId(), destination.getId(), amount))
                .as("the claim looks abandoned by the clock, but money has already moved")
                .isInstanceOf(IdempotencyConflictException.class);

        assertThat(ledgerRepository.count())
                .as("no second transfer was posted")
                .isEqualTo(ledgerBefore);
        assertThat(balanceOf(source.getId())).isEqualByComparingTo(money("600.0000"));
        assertThat(statusOf(key))
                .as("the wedged record is left exactly as found, for a human to resolve")
                .isEqualTo(MovementStatus.CLAIMED);

        // The service-level pre-check produced the error above, but it is only advisory.
        // Assert the authoritative guard independently: even called directly, with the
        // staleness window wide open and the correct generation, the database refuses.
        int rowsTakenOver = inTransaction(() -> transferRequests.takeOverAbandonedClaim(
                claimId, 0L, java.time.Instant.now().plusSeconds(60), java.time.Instant.now()));
        assertThat(rowsTakenOver)
                .as("the NOT EXISTS inside the takeover UPDATE is the real guard, "
                        + "not the service-level pre-check")
                .isZero();
    }

    @Test
    @DisplayName("A live claim within its timeout is never eligible for takeover")
    void freshClaimIsNotTakenOver() {
        Account source = accountWithBalance(money("500.0000"));
        Account destination = accountWithBalance(money("0.0000"));
        String key = "fresh-claim";
        BigDecimal amount = money("100.0000");

        MovementCommand command = new MovementCommand(
                key, MovementKind.TRANSFER, source.getId(), destination.getId(), amount, null);
        Long claimId = seedClaim(command);
        // No backdating: the claim is current.

        assertThatThrownBy(() -> transferService.transferAsSystem(
                key, source.getId(), destination.getId(), amount))
                .isInstanceOf(IdempotencyConflictException.class);

        // And the fence itself refuses, because claimed_at is not older than staleBefore.
        int rowsTakenOver = inTransaction(() -> transferRequests.takeOverAbandonedClaim(
                claimId, 0L, java.time.Instant.now().minusSeconds(900), java.time.Instant.now()));
        assertThat(rowsTakenOver).isZero();

        assertThat(balanceOf(source.getId())).isEqualByComparingTo(money("500.0000"));
        assertThat(generationOf(key)).isEqualTo(0L);
    }

    /** A takeover attempt against a generation that has already moved on matches nothing. */
    @Test
    @DisplayName("Takeover fenced on a superseded generation affects zero rows")
    void takeoverWithStaleGenerationIsRejected() {
        Account source = accountWithBalance(money("500.0000"));
        Account destination = accountWithBalance(money("0.0000"));
        String key = "double-takeover";
        BigDecimal amount = money("50.0000");

        MovementCommand command = new MovementCommand(
                key, MovementKind.TRANSFER, source.getId(), destination.getId(), amount, null);
        Long claimId = seedAbandonedClaim(command);

        var now = java.time.Instant.now();
        var staleBefore = now.plusSeconds(60);

        assertThat(inTransaction(() -> transferRequests.takeOverAbandonedClaim(claimId, 0L, staleBefore, now)))
                .as("first takeover wins")
                .isEqualTo(1);
        assertThat(generationOf(key)).isEqualTo(1L);

        assertThat(inTransaction(() -> transferRequests.takeOverAbandonedClaim(claimId, 0L, staleBefore, now)))
                .as("a second caller still holding generation 0 is refused")
                .isZero();
        assertThat(generationOf(key))
                .as("the losing takeover did not bump the generation")
                .isEqualTo(1L);
    }

    // --- helpers -------------------------------------------------------------------

    private Long seedClaim(MovementCommand command) {
        jdbc.update("""
                INSERT INTO transfer_request
                    (idempotency_key, kind, source_account_id, destination_account_id,
                     amount, currency, status, claimed_at, claim_generation, request_hash)
                VALUES (?, ?, ?, ?, CAST(? AS NUMERIC), 'USD', 'CLAIMED', now(), 0, ?)
                """,
                command.idempotencyKey(),
                command.kind().name(),
                command.sourceAccountId(),
                command.destinationAccountId(),
                command.amount().toPlainString(),
                RequestFingerprint.of(command.normalised()));

        return transferRequests.findScopedByIdempotencyKey(null, command.idempotencyKey())
                .map(TransferRequest::getId)
                .orElseThrow();
    }

    private Long seedAbandonedClaim(MovementCommand command) {
        Long claimId = seedClaim(command);
        // Backdate well past the configured PT15M timeout.
        jdbc.update("UPDATE transfer_request SET claimed_at = now() - interval '2 hours' WHERE id = ?",
                claimId);
        return claimId;
    }

    /**
     * Writes the ledger entries and balance changes a movement would have written, without
     * flipping the claim's status -- the crash-mid-commit state.
     */
    private void postLedgerEntriesByHand(Long claimId, Long sourceId, Long destinationId, BigDecimal amount) {
        jdbc.update("UPDATE account SET balance = balance - CAST(? AS NUMERIC) WHERE id = ?",
                amount.toPlainString(), sourceId);
        jdbc.update("UPDATE account SET balance = balance + CAST(? AS NUMERIC) WHERE id = ?",
                amount.toPlainString(), destinationId);
        jdbc.update("""
                INSERT INTO ledger_entry (transfer_id, account_id, direction, amount, balance_after)
                SELECT ?, ?, 'DEBIT', CAST(? AS NUMERIC), a.balance FROM account a WHERE a.id = ?
                """, claimId, sourceId, amount.toPlainString(), sourceId);
        jdbc.update("""
                INSERT INTO ledger_entry (transfer_id, account_id, direction, amount, balance_after)
                SELECT ?, ?, 'CREDIT', CAST(? AS NUMERIC), a.balance FROM account a WHERE a.id = ?
                """, claimId, destinationId, amount.toPlainString(), destinationId);
    }

    private MovementStatus statusOf(String key) {
        return transferRequests.findScopedByIdempotencyKey(null, key)
                .map(TransferRequest::getStatus)
                .orElseThrow(() -> new AssertionError("No transfer_request for key " + key));
    }

    private long generationOf(String key) {
        return transferRequests.findScopedByIdempotencyKey(null, key)
                .map(TransferRequest::getClaimGeneration)
                .orElseThrow(() -> new AssertionError("No transfer_request for key " + key));
    }
}

