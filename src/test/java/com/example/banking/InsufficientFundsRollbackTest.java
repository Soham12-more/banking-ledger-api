package com.example.banking;

import com.example.banking.domain.Account;
import com.example.banking.domain.MovementStatus;
import com.example.banking.exception.InsufficientFundsException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Test 3: an insufficient-funds transfer rolls back with zero ledger rows written.
 *
 * The check happens after both accounts are locked, so a naive implementation could
 * easily leave a half-finished movement behind: a debit with no matching credit, or a
 * balance change with no entry. Throwing a runtime exception out of the
 * {@code @Transactional} method rolls the whole money unit back.
 *
 * <p><b>Changed in Phase 2 step 0c.</b> Phase 1 asserted that the idempotency row was
 * rolled back too, leaving {@code transfer_request} empty. That is no longer true, and
 * deliberately so: the claim is now committed before the movement runs, so it survives
 * the rollback and is marked FAILED. The guarantee about MONEY is unchanged -- zero
 * ledger rows, zero balance movement -- and the client may still retry with the same key,
 * which {@link IdempotencyClaimStateTest#replayOnFailedAllowsRetry()} covers.
 */
class InsufficientFundsRollbackTest extends AbstractIntegrationTest {

    @Test
    @DisplayName("Insufficient funds writes no ledger rows at all")
    void insufficientFundsLeavesNoTrace() {
        // Both accounts open at zero and are never funded, so a clean rollback means the
        // ledger is not merely unchanged but literally empty.
        Account source = accountWithBalance(BigDecimal.ZERO);
        Account destination = accountWithBalance(BigDecimal.ZERO);

        assertThat(ledgerRepository.count()).isZero();

        String key = "overdraft-attempt";

        assertThatThrownBy(() -> transferService.transferAsSystem(
                key, source.getId(), destination.getId(), money("100.0000")))
                .isInstanceOf(InsufficientFundsException.class)
                .hasMessageContaining(String.valueOf(source.getId()));

        assertThat(ledgerRepository.count())
                .as("a failed transfer must write no ledger entries")
                .isZero();

        // The claim survives as a FAILED record rather than vanishing. That is what makes
        // a crash distinguishable from a rejection, and the FAILED state is what permits
        // a retry on the same key.
        assertThat(transferRequestRepository.count()).isEqualTo(1L);
        assertThat(transferRequestRepository.findScopedByIdempotencyKey(null, key))
                .get()
                .satisfies(claim -> {
                    assertThat(claim.getStatus()).isEqualTo(MovementStatus.FAILED);
                    assertThat(claim.getFailureCode()).isEqualTo("insufficient-funds");
                    assertThat(claim.getCompletedAt())
                            .as("a failed movement has no completion time")
                            .isNull();
                });

        assertThat(balanceOf(source.getId())).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(balanceOf(destination.getId())).isEqualByComparingTo(BigDecimal.ZERO);

        assertLedgerReconciles();
    }

    @Test
    @DisplayName("A partially-funded account cannot be overdrawn by one cent")
    void cannotOverdrawByTheSmallestUnit() {
        Account source = accountWithBalance(money("100.0000"));
        Account destination = accountWithBalance(BigDecimal.ZERO);

        long ledgerRowsBefore = ledgerRepository.count();

        assertThatThrownBy(() -> transferService.transferAsSystem(
                "one-cent-over", source.getId(), destination.getId(), money("100.0001")))
                .isInstanceOf(InsufficientFundsException.class);

        assertThat(ledgerRepository.count()).isEqualTo(ledgerRowsBefore);
        assertThat(balanceOf(source.getId())).isEqualByComparingTo(money("100.0000"));

        // The exact-boundary transfer must still succeed.
        transferService.transferAsSystem("exact-boundary", source.getId(), destination.getId(), money("100.0000"));
        assertThat(balanceOf(source.getId())).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(balanceOf(destination.getId())).isEqualByComparingTo(money("100.0000"));

        assertLedgerReconciles();
    }
}

