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
 * Test 2: opposing-direction concurrent transfers complete without deadlock.
 *
 * A -> B and B -> A both need locks on both rows. If each transaction locked its own
 * source first and its destination second, the two directions would request the rows in
 * opposite orders and form a wait cycle:
 *
 * <pre>
 *   T1 (A->B) holds A, wants B
 *   T2 (B->A) holds B, wants A
 * </pre>
 *
 * Postgres would notice after {@code deadlock_timeout} (1s by default) and abort one of
 * them with SQLSTATE 40P01, surfacing in Spring as a
 * {@code CannotAcquireLockException}. TransferExecutor avoids this by sorting the two
 * account ids and locking the lower one first, regardless of transfer direction, so both
 * directions request the rows in the same global order and no cycle can form.
 *
 * If the ordering rule in TransferExecutor is removed, this test fails: some tasks throw
 * a deadlock exception, and the run takes seconds rather than milliseconds because every
 * deadlock costs a full detection timeout.
 */
class OpposingTransferDeadlockTest extends AbstractIntegrationTest {

    private static final int PAIRS = 40;
    private static final int THREADS = 16;

    @Test
    @DisplayName("Opposing-direction transfers complete without deadlock")
    void opposingTransfersDoNotDeadlock() throws Exception {
        Account left = accountWithBalance(money("5000.0000"));
        Account right = accountWithBalance(money("5000.0000"));
        BigDecimal totalBefore = balanceOf(left.getId()).add(balanceOf(right.getId()));

        BigDecimal amount = money("25.0000");

        // Interleave the two directions so opposing transfers are in flight together.
        List<Runnable> tasks = new ArrayList<>();
        for (int i = 0; i < PAIRS; i++) {
            tasks.add(() -> transferService.transferAsSystem("l2r-" + UUID.randomUUID(),
                    left.getId(), right.getId(), amount));
            tasks.add(() -> transferService.transferAsSystem("r2l-" + UUID.randomUUID(),
                    right.getId(), left.getId(), amount));
        }

        List<Throwable> failures = runConcurrently(THREADS, tasks);

        assertThat(failures)
                .as("no transfer should fail; a deadlock would show up here as "
                        + "CannotAcquireLockException / SQLSTATE 40P01")
                .isEmpty();

        // Equal traffic in both directions, so both balances should be back where they
        // started -- and, more importantly, all 80 transfers actually happened.
        assertThat(balanceOf(left.getId())).isEqualByComparingTo(money("5000.0000"));
        assertThat(balanceOf(right.getId())).isEqualByComparingTo(money("5000.0000"));
        assertThat(balanceOf(left.getId()).add(balanceOf(right.getId())))
                .isEqualByComparingTo(totalBefore);

        assertThat(transferRequestRepository.count())
                .as("every submitted transfer committed")
                .isEqualTo(PAIRS * 2L + 2L);

        assertLedgerReconciles();
    }
}

