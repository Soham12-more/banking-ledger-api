package com.example.banking.service;

import com.example.banking.domain.MovementKind;

import java.math.BigDecimal;

/**
 * A request to move {@code amount} from one account to another.
 *
 * Deposits and withdrawals are expressed here too, with the bank's SYSTEM account on
 * the other side -- see {@link com.example.banking.domain.TransferRequest}.
 *
 * @param idempotencyKey client-supplied for transfers, server-generated for teller
 *                       deposits and withdrawals; never null
 */
public record MovementCommand(
        String idempotencyKey,
        MovementKind kind,
        Long sourceAccountId,
        Long destinationAccountId,
        BigDecimal amount,
        /**
         * The authenticated principal initiating this movement; null for system-initiated
         * movements. Scopes the idempotency key and records the audit trail. Callers must
         * source this from the security context, never from client input -- see
         * V5__scope_idempotency_per_caller.sql.
         */
        Long initiatedByCustomerId) {

    /**
     * Returns this command with the amount at the canonical money scale.
     *
     * Called once, before the fingerprint is computed and before the claim is written, so
     * that the hash, the stored amount and the posted amount all derive from the same
     * value. Without it, a client sending {@code 100} and then retrying with
     * {@code 100.00} would hash differently and be refused as a key reuse, even though
     * both are the same amount and both round-trip identically through NUMERIC(19,4).
     */
    public MovementCommand normalised() {
        return new MovementCommand(idempotencyKey, kind, sourceAccountId, destinationAccountId,
                amount.setScale(com.example.banking.domain.Account.MONEY_SCALE,
                        java.math.RoundingMode.UNNECESSARY),
                initiatedByCustomerId);
    }
}
