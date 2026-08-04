package com.example.banking.exception;

/**
 * Base of the typed exception hierarchy. Phase 2 maps each subclass onto an RFC 7807
 * {@code application/problem+json} response from a single {@code @RestControllerAdvice};
 * the {@link #getProblemType()} slug becomes the problem "type" URI suffix so the
 * mapping stays data-driven rather than a growing if/else over exception classes.
 *
 * These are all unchecked and all roll the transaction back. That is the point: a
 * business rule violation mid-transfer must take the paired ledger rows with it.
 */
public abstract class BankingException extends RuntimeException {

    protected BankingException(String message) {
        super(message);
    }

    /** Kebab-case slug identifying the problem type, e.g. {@code insufficient-funds}. */
    public abstract String getProblemType();
}
