package com.example.banking.domain;

/**
 * Lifecycle of an idempotency record. See V2__idempotency_claim_status.sql for why the
 * claim is a durable state of its own rather than an implicit one.
 */
public enum MovementStatus {

    /**
     * The key is claimed and a movement is in flight. Money may or may not have moved
     * yet, so a replay cannot be answered -- it gets 409 Conflict. A claim older than
     * the configured timeout is considered abandoned and may be taken over.
     */
    CLAIMED,

    /** Money moved. The ledger entries exist and a replay returns the original result. */
    COMPLETED,

    /**
     * The movement was attempted and rejected. No ledger entries were written, so the
     * key may be retried.
     */
    FAILED
}
