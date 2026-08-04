package com.example.banking.exception;

/**
 * An Idempotency-Key was replayed with different parameters than it was first used for.
 *
 * Maps to 422 Unprocessable Content. Refusing is the only safe answer: returning the
 * stored result would answer a question the caller did not ask, and executing the new
 * parameters under the old record would leave that record describing a movement
 * different from the ledger entries written beneath it.
 */
public class IdempotencyKeyReuseException extends BankingException {

    private final String idempotencyKey;

    public IdempotencyKeyReuseException(String idempotencyKey) {
        super("This idempotency key was already used for a different request");
        this.idempotencyKey = idempotencyKey;
    }

    @Override
    public String getProblemType() {
        return "idempotency-key-reuse";
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }
}
