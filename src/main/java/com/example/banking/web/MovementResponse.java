package com.example.banking.web;

import com.example.banking.domain.MovementKind;
import com.example.banking.domain.MovementStatus;
import com.example.banking.service.MovementResult;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Wire form of a completed movement.
 *
 * {@code replayed} is exposed on purpose: a client that retried after a timeout deserves
 * to know whether this call moved the money or merely reported a movement that had
 * already happened. Hiding it would make a retry indistinguishable from a fresh transfer
 * and force clients to reconcile by other means.
 */
public record MovementResponse(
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

    public static MovementResponse from(MovementResult result) {
        return new MovementResponse(
                result.transferId(),
                result.idempotencyKey(),
                result.kind(),
                result.sourceAccountId(),
                result.destinationAccountId(),
                result.amount(),
                result.currency(),
                result.status(),
                result.sourceBalanceAfter(),
                result.destinationBalanceAfter(),
                result.completedAt(),
                result.replayed());
    }
}
