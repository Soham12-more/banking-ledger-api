package com.example.banking.service;

import com.example.banking.domain.MovementKind;
import com.example.banking.domain.MovementStatus;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Outcome of a money movement.
 *
 * @param replayed true when this response was reconstructed from a previously stored
 *                 movement because the Idempotency-Key had already been used. The money
 *                 moved exactly once; this call did not move it again.
 */
public record MovementResult(
        Long transferId,
        String idempotencyKey,
        MovementKind kind,
        Long sourceAccountId,
        Long destinationAccountId,
        BigDecimal amount,
        String currency,
        MovementStatus status,
        BigDecimal sourceBalanceAfter,
        BigDecimal destinationBalanceAfter,
        Instant completedAt,
        boolean replayed) {

    public MovementResult asReplay() {
        return new MovementResult(transferId, idempotencyKey, kind, sourceAccountId,
                destinationAccountId, amount, currency, status, sourceBalanceAfter,
                destinationBalanceAfter, completedAt, true);
    }
}
