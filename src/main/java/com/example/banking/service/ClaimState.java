package com.example.banking.service;

import com.example.banking.domain.MovementStatus;

import java.time.Duration;
import java.time.Instant;

/**
 * A snapshot of an idempotency record, read outside the money transaction so
 * {@link TransferService} can decide what a replay deserves.
 *
 * Every field here is advisory. The record can change between this snapshot being taken
 * and the caller acting on it, which is why each action is a conditional update fenced on
 * {@link #generation()} rather than a plain write.
 */
public record ClaimState(Long id,
                         MovementStatus status,
                         Instant claimedAt,
                         long generation,
                         String requestHash) {

    /**
     * Whether this claim's clock has run out.
     *
     * Necessary but not sufficient for takeover: time alone cannot tell a dead process
     * from a slow one. The takeover UPDATE additionally requires that no ledger entries
     * exist, and the completion path is fenced on the generation, so a slow process that
     * gets superseded here fails at commit instead of double-spending.
     */
    public boolean isPastClaimTimeout(Instant now, Duration timeout) {
        return status == MovementStatus.CLAIMED && claimedAt.plus(timeout).isBefore(now);
    }

    /**
     * Whether a replay describes the same request this key was first used for.
     *
     * Compared by payload fingerprint and applied on EVERY replay, not just retries after
     * failure. Answering a mismatched replay is worse than refusing it: on a COMPLETED
     * record it would return the result of a movement the caller never asked for, and on
     * a FAILED one it would execute the new parameters under a record still describing
     * the old ones.
     */
    public boolean matches(String requestFingerprint) {
        return requestHash.equals(requestFingerprint);
    }
}
