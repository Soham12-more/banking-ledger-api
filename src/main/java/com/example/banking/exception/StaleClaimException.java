package com.example.banking.exception;

/**
 * The executor tried to complete a claim it no longer owns: its fence token
 * ({@code claim_generation}) had been superseded by a takeover.
 *
 * Raised inside the money transaction and therefore rolls it back, discarding the ledger
 * entries the superseded process had already written. That rollback is the point -- it is
 * what stops a revived slow process from committing a second copy of a transfer that
 * someone else has already performed.
 *
 * Maps to 409 Conflict: from the caller's side another attempt on the same key won, so
 * the correct move is to re-read rather than to treat this as a server fault.
 */
public class StaleClaimException extends BankingException {

    private final Long claimId;
    private final long expectedGeneration;

    public StaleClaimException(Long claimId, long expectedGeneration) {
        super("Claim %d is no longer held at generation %d; it was taken over"
                .formatted(claimId, expectedGeneration));
        this.claimId = claimId;
        this.expectedGeneration = expectedGeneration;
    }

    @Override
    public String getProblemType() {
        return "claim-superseded";
    }

    public Long getClaimId() {
        return claimId;
    }

    public long getExpectedGeneration() {
        return expectedGeneration;
    }
}
