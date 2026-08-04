package com.example.banking.service;

import com.example.banking.domain.Account;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Canonical hash of a movement request, stored alongside the idempotency claim.
 *
 * An idempotency key identifies one request. Storing a fingerprint of that request lets
 * every replay be checked against what the key was originally used for, instead of
 * trusting the caller to reuse keys correctly.
 *
 * <p>Canonicalisation matters more than the hash function here. The amount is scaled to
 * {@link Account#MONEY_SCALE} before hashing, so {@code 100}, {@code 100.00} and
 * {@code 100.0000} -- which are the same amount of money and are indistinguishable once
 * stored in NUMERIC(19,4) -- produce the same fingerprint. Hashing
 * {@code BigDecimal.toString()} directly would make an unchanged request look like a
 * different one purely because the client formatted it differently, which would turn a
 * legitimate retry into a spurious 422.
 */
public final class RequestFingerprint {

    private RequestFingerprint() {
    }

    /**
     * Fields chosen because they are exactly what determines where the money goes:
     * kind, both endpoints, and how much. Not included: the idempotency key itself (it is
     * the lookup key, so including it would be circular) and any timestamp (which would
     * differ on every legitimate retry and defeat the whole check).
     */
    public static String of(MovementCommand command) {
        BigDecimal canonicalAmount = command.amount()
                .setScale(Account.MONEY_SCALE, RoundingMode.UNNECESSARY);

        // Field separator that cannot appear in any component, so ("a","bc") and
        // ("ab","c") cannot collide into the same input string.
        String canonical = String.join("|",
                command.kind().name(),
                String.valueOf(command.sourceAccountId()),
                String.valueOf(command.destinationAccountId()),
                canonicalAmount.toPlainString());

        return sha256Hex(canonical);
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandated by the JLS for every conforming JRE.
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
