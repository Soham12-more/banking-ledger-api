package com.example.banking;

import com.example.banking.domain.Account;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Test 1: 50 concurrent transfers between the same two accounts.
 *
 * This is the test the whole design exists to pass. Without a write lock, the
 * read-check-write inside TransferExecutor is a lost-update race: two threads read the
 * same balance, each computes its own "after" value, and the second write silently
 * discards the first. Money is created or destroyed, and the materialised balance stops
 * agreeing with the ledger -- which is precisely what the reconciliation assertion at
 * the end would catch.
 */
class ConcurrencyTest extends AbstractIntegrationTest {

    private static final int TRANSFER_COUNT = 50;
    private static final int THREADS = 8;

    @Test
    @DisplayName("50 concurrent transfers conserve money and reconcile exactly")
    void concurrentTransfersConserveMoneyAndReconcile() throws Exception {
        Account source = accountWithBalance(money("1000.0000"));
        Account destination = accountWithBalance(money("1000.0000"));
        BigDecimal totalBefore = balanceOf(source.getId()).add(balanceOf(destination.getId()));

        BigDecimal amount = money("10.0000");

        List<Runnable> transfers = new ArrayList<>();
        for (int i = 0; i < TRANSFER_COUNT; i++) {
            transfers.add(() -> transferService.transferAsSystem(
                    "concurrent-" + UUID.randomUUID(),
                    source.getId(), destination.getId(), amount));
        }

        List<Throwable> failures = runConcurrently(THREADS, transfers);

        assertThat(failures)
                .as("every transfer should settle; none should fail")
                .isEmpty();

        BigDecimal sourceAfter = balanceOf(source.getId());
        BigDecimal destinationAfter = balanceOf(destination.getId());

        // Conservation: the pair holds exactly as much money as it started with.
        assertThat(sourceAfter.add(destinationAfter))
                .as("no money created or destroyed")
                .isEqualByComparingTo(totalBefore);

        // Stronger than conservation. A lost update could in principle leave the sum
        // intact while both balances are individually wrong, so assert the exact split
        // as well -- all 50 transfers must have landed, not just a self-consistent
        // subset of them.
        BigDecimal moved = amount.multiply(BigDecimal.valueOf(TRANSFER_COUNT));
        assertThat(sourceAfter).isEqualByComparingTo(money("1000.0000").subtract(moved));
        assertThat(destinationAfter).isEqualByComparingTo(money("1000.0000").add(moved));

        // Each transfer wrote its pair of ledger rows, plus the two seeding deposits.
        assertThat(ledgerRepository.count()).isEqualTo(TRANSFER_COUNT * 2L + 4L);
        assertThat(transferRequestRepository.count()).isEqualTo(TRANSFER_COUNT + 2L);

        assertLedgerReconciles();
    }
}

