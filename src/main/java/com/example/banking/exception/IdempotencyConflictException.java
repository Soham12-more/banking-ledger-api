package com.example.banking.exception;

/**
 * A request replayed an Idempotency-Key whose original attempt is still in flight.
 *
 * Maps to 409 Conflict. The caller is told to retry later rather than being given either
 * of the two wrong answers: a success (which would imply money moved when it may not
 * have) or a 500 with a raw duplicate-key error (which leaks the schema and reads as a
 * server fault when it is really a benign race).
 */
public class IdempotencyConflictException extends BankingException {

    private final String idempotencyKey;

    public IdempotencyConflictException(String idempotencyKey) {
        super("A request with this idempotency key is already in progress");
        this.idempotencyKey = idempotencyKey;
    }

    @Override
    public String getProblemType() {
        return "idempotency-conflict";
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }
}
