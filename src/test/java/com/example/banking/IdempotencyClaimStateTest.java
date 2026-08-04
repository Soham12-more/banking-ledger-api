package com.example.banking;

import com.example.banking.domain.Account;
import com.example.banking.domain.MovementKind;
import com.example.banking.domain.MovementStatus;
import com.example.banking.domain.TransferRequest;
import com.example.banking.exception.IdempotencyConflictException;
import com.example.banking.exception.IdempotencyKeyReuseException;
import com.example.banking.exception.InsufficientFundsException;
import com.example.banking.service.MovementCommand;
import com.example.banking.service.MovementResult;
import com.example.banking.service.RequestFingerprint;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 2, step 0c: the idempotency record's lifecycle, tested deterministically.
 *
 * The concurrent version of this lives in {@link IdempotencyTest}, but a 12-thread race
 * cannot pin down which state a replay observed -- it depends on who wins. These tests
 * seed each state directly and assert the rule for it in isolation, so a regression names
 * the broken transition rather than showing up as an intermittent failure.
 */
class IdempotencyClaimStateTest extends AbstractIntegrationTest {

    @Test
    @DisplayName("Replay on COMPLETED returns the original result")
    void replayOnCompletedReturnsOriginal() {
        Account source = accountWithBalance(money("500.0000"));
        Account destination = accountWithBalance(money("0.0000"));
        String key = "completed-key";

        MovementResult first = transferService.transferAsSystem(key, source.getId(), destination.getId(), money("120.0000"));
        assertThat(statusOf(key)).isEqualTo(MovementStatus.COMPLETED);

        MovementResult replay = transferService.transferAsSystem(key, source.getId(), destination.getId(), money("120.0000"));

        assertThat(replay.replayed()).isTrue();
        assertThat(replay.transferId()).isEqualTo(first.transferId());
        assertThat(balanceOf(source.getId()))
                .as("money moved once")
                .isEqualByComparingTo(money("380.0000"));
        assertLedgerReconciles();
    }

    /**
     * The case Phase 1 could not express at all. The winner has claimed the key and is
     * still working; the replay must be told "in progress", not handed a success and not
     * a duplicate-key 500.
     */
    @Test
    @DisplayName("Replay on a fresh CLAIMED record is a conflict, not a success and not a 500")
    void replayOnClaimedIsRejectedAsConflict() {
        Account source = accountWithBalance(money("500.0000"));
        Account destination = accountWithBalance(money("0.0000"));
        String key = "in-flight-key";

        seedClaim(key, source.getId(), destination.getId(), "75.0000", MovementStatus.CLAIMED);
        long ledgerBefore = ledgerRepository.count();

        assertThatThrownBy(() -> transferService.transferAsSystem(
                key, source.getId(), destination.getId(), money("75.0000")))
                .isInstanceOf(IdempotencyConflictException.class)
                .hasMessageContaining("in progress");

        assertThat(ledgerRepository.count())
                .as("the loser moved no money")
                .isEqualTo(ledgerBefore);
        assertThat(balanceOf(source.getId())).isEqualByComparingTo(money("500.0000"));
        assertThat(statusOf(key))
                .as("the winner's claim is left alone")
                .isEqualTo(MovementStatus.CLAIMED);
    }

    /**
     * The crash scenario the status column exists for: a process claimed the key and died
     * before executing. Without a staleness rule the key would be wedged forever and the
     * client could never retry, which is a worse failure than the one being prevented.
     */
    @Test
    @DisplayName("Replay on an abandoned CLAIMED record takes the claim over and proceeds")
    void abandonedClaimIsTakenOver() {
        Account source = accountWithBalance(money("500.0000"));
        Account destination = accountWithBalance(money("0.0000"));
        String key = "abandoned-key";

        seedClaim(key, source.getId(), destination.getId(), "200.0000", MovementStatus.CLAIMED);
        // Backdate the claim well past the configured PT15M timeout.
        jdbc.update("UPDATE transfer_request SET claimed_at = now() - interval '2 hours' "
                + "WHERE idempotency_key = ?", key);

        MovementResult result = transferService.transferAsSystem(
                key, source.getId(), destination.getId(), money("200.0000"));

        assertThat(result.replayed()).isFalse();
        assertThat(balanceOf(source.getId())).isEqualByComparingTo(money("300.0000"));
        assertThat(balanceOf(destination.getId())).isEqualByComparingTo(money("200.0000"));
        assertThat(statusOf(key)).isEqualTo(MovementStatus.COMPLETED);
        assertLedgerReconciles();
    }

    @Test
    @DisplayName("Replay on FAILED allows a fresh attempt")
    void replayOnFailedAllowsRetry() {
        Account source = accountWithBalance(money("50.0000"));
        Account destination = accountWithBalance(money("0.0000"));
        String key = "retry-after-failure";
        long ledgerBefore = ledgerRepository.count();

        // First attempt fails on funds. The claim survives the rollback as FAILED.
        assertThatThrownBy(() -> transferService.transferAsSystem(
                key, source.getId(), destination.getId(), money("500.0000")))
                .isInstanceOf(InsufficientFundsException.class);

        assertThat(statusOf(key)).isEqualTo(MovementStatus.FAILED);
        assertThat(failureCodeOf(key)).isEqualTo("insufficient-funds");
        assertThat(ledgerRepository.count())
                .as("the failed attempt wrote no ledger entries")
                .isEqualTo(ledgerBefore);

        // Fund the account, then retry with the SAME key.
        transferService.depositAsSystem("top-up", source.getId(), money("1000.0000"));

        MovementResult retry = transferService.transferAsSystem(
                key, source.getId(), destination.getId(), money("500.0000"));

        assertThat(retry.replayed()).isFalse();
        assertThat(statusOf(key)).isEqualTo(MovementStatus.COMPLETED);
        assertThat(balanceOf(source.getId())).isEqualByComparingTo(money("550.0000"));
        assertThat(balanceOf(destination.getId())).isEqualByComparingTo(money("500.0000"));
        assertLedgerReconciles();
    }

    /**
     * Step 0.5 item 5: the payload check now applies on EVERY replay, not just retries
     * after a failure.
     *
     * Returning the original response here would be actively wrong -- the caller asked to
     * move 250 and would be told, with a success, about a movement of 100 it never
     * requested. Refusing is the only answer that cannot mislead.
     */
    @Test
    @DisplayName("Replaying a COMPLETED key with a different amount is 422, not the original response")
    void completedKeyReplayedWithDifferentAmountIsRefused() {
        Account source = accountWithBalance(money("500.0000"));
        Account destination = accountWithBalance(money("0.0000"));
        String key = "reused-key";

        MovementResult original = transferService.transferAsSystem(
                key, source.getId(), destination.getId(), money("100.0000"));
        assertThat(statusOf(key)).isEqualTo(MovementStatus.COMPLETED);

        assertThatThrownBy(() -> transferService.transferAsSystem(
                key, source.getId(), destination.getId(), money("250.0000")))
                .as("must not quietly return the original 100.0000 movement")
                .isInstanceOf(IdempotencyKeyReuseException.class);

        assertThat(balanceOf(source.getId()))
                .as("only the original movement happened")
                .isEqualByComparingTo(money("400.0000"));
        assertThat(ledgerRepository.findByTransferIdOrderByIdAsc(original.transferId())).hasSize(2);
        assertLedgerReconciles();
    }

    @Test
    @DisplayName("Replaying a COMPLETED key with a different destination is refused")
    void completedKeyReplayedWithDifferentDestinationIsRefused() {
        Account source = accountWithBalance(money("500.0000"));
        Account destination = accountWithBalance(money("0.0000"));
        Account elsewhere = accountWithBalance(money("0.0000"));
        String key = "redirected-key";

        transferService.transferAsSystem(key, source.getId(), destination.getId(), money("100.0000"));

        assertThatThrownBy(() -> transferService.transferAsSystem(
                key, source.getId(), elsewhere.getId(), money("100.0000")))
                .isInstanceOf(IdempotencyKeyReuseException.class);

        assertThat(balanceOf(elsewhere.getId()))
                .as("the redirected replay moved nothing")
                .isEqualByComparingTo(BigDecimal.ZERO);
        assertLedgerReconciles();
    }

    /**
     * The other side of the fingerprint contract: the same amount written differently is
     * the same request. Canonicalising to the money scale before hashing is what stops a
     * client that formats "100" one time and "100.00" the next from being told its
     * perfectly valid retry is a key reuse.
     */
    @Test
    @DisplayName("A replay whose amount differs only in scale is a replay, not a reuse")
    void differentScaleSameAmountStillReplays() {
        Account source = accountWithBalance(money("500.0000"));
        Account destination = accountWithBalance(money("0.0000"));
        String key = "scale-insensitive";

        MovementResult first = transferService.transferAsSystem(
                key, source.getId(), destination.getId(), new BigDecimal("100"));

        MovementResult replay = transferService.transferAsSystem(
                key, source.getId(), destination.getId(), new BigDecimal("100.00"));

        assertThat(replay.replayed()).isTrue();
        assertThat(replay.transferId()).isEqualTo(first.transferId());
        assertThat(balanceOf(source.getId())).isEqualByComparingTo(money("400.0000"));
        assertLedgerReconciles();
    }

    private void seedClaim(String key, Long sourceId, Long destinationId,
                           String amount, MovementStatus status) {
        MovementCommand command = new MovementCommand(
                key, MovementKind.TRANSFER, sourceId, destinationId, money(amount), null);

        jdbc.update("""
                INSERT INTO transfer_request
                    (idempotency_key, kind, source_account_id, destination_account_id,
                     amount, currency, status, claimed_at, claim_generation, request_hash)
                VALUES (?, 'TRANSFER', ?, ?, CAST(? AS NUMERIC), 'USD', ?, now(), 0, ?)
                """, key, sourceId, destinationId, amount, status.name(),
                RequestFingerprint.of(command));
    }

    private MovementStatus statusOf(String key) {
        return transferRequestRepository.findScopedByIdempotencyKey(null, key)
                .map(TransferRequest::getStatus)
                .orElseThrow(() -> new AssertionError("No transfer_request for key " + key));
    }

    private String failureCodeOf(String key) {
        return transferRequestRepository.findScopedByIdempotencyKey(null, key)
                .map(TransferRequest::getFailureCode)
                .orElseThrow(() -> new AssertionError("No transfer_request for key " + key));
    }

    /** Guards against the seeding helper silently drifting from the entity mapping. */
    @Test
    @DisplayName("Seeded claims are readable through JPA")
    void seededClaimIsReadableThroughJpa() {
        Account source = accountWithBalance(BigDecimal.ZERO);
        Account destination = accountWithBalance(BigDecimal.ZERO);
        seedClaim("sanity", source.getId(), destination.getId(), "1.0000", MovementStatus.CLAIMED);

        TransferRequest claim = transferRequestRepository.findScopedByIdempotencyKey(null, "sanity").orElseThrow();
        assertThat(claim.getStatus()).isEqualTo(MovementStatus.CLAIMED);
        assertThat(claim.getCompletedAt()).isNull();
        assertThat(claim.getClaimedAt()).isNotNull();
    }
}

