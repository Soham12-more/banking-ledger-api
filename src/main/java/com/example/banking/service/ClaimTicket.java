package com.example.banking.service;

/**
 * Proof that a caller currently owns an idempotency claim, and at which generation.
 *
 * The generation is a fence token: it is handed out when the claim is acquired and must
 * be presented to complete or fail it. Holding a ticket is not proof of ownership at the
 * time it is used -- a takeover may have happened in between -- which is the entire
 * point. Ownership is verified by the database when the ticket is presented, not when it
 * is issued.
 */
public record ClaimTicket(Long claimId, long generation) {
}
