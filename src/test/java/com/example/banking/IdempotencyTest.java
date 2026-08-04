package com.example.banking;

import com.example.banking.domain.Account;
import com.example.banking.domain.MovementStatus;
import com.example.banking.exception.IdempotencyConflictException;
import com.example.banking.service.MovementResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Test 4: replaying an Idempotency-Key returns the original result and moves money once.
 *
 * Both the sequential replay (client retries after a timeout) and the concurrent replay
 * (client retries while the original is still in flight) are covered. The concurrent
 * case is the one that needs the UNIQUE constraint: a plain "look it up, and if absent
 * do the transfer" check would let both callers past the lookup before either committed.
 */
class IdempotencyTest extends AbstractIntegrationTest {

    @Test
    @DisplayName("Sequential replay returns the original result without moving money again")
    void sequentialReplayIsANoOp() {
        Account source = accountWithBalance(money("500.0000"));
        Account destination = accountWithBalance(money("0.0000"));

        String key = "client-key-abc-123";
        BigDecimal amount = money("125.5000");

        MovementResult first = transferService.transferAsSystem(key, source.getId(), destination.getId(), amount);

        assertThat(first.replayed()).isFalse();
        assertThat(balanceOf(source.getId())).isEqualByComparingTo(money("374.5000"));
        assertThat(balanceOf(destination.getId())).isEqualByComparingTo(money("125.5000"));

        long ledgerRowsAfterFirst = ledgerRepository.count();

        MovementResult replay = transferService.transferAsSystem(key, source.getId(), destination.getId(), amount);

        assertThat(replay.replayed())
                .as("the caller is told this was a replay")
                .isTrue();
        assertThat(replay.transferId())
                .as("the same movement is returned, not a new one")
                .isEqualTo(first.transferId());
        assertThat(replay.amount()).isEqualByComparingTo(first.amount());
        assertThat(replay.sourceBalanceAfter())
                .as("the replay reports the balance as of the original movement")
                .isEqualByComparingTo(first.sourceBalanceAfter());
        assertThat(replay.destinationBalanceAfter())
                .isEqualByComparingTo(first.destinationBalanceAfter());

        assertThat(balanceOf(source.getId()))
                .as("money moved exactly once")
                .isEqualByComparingTo(money("374.5000"));
        assertThat(balanceOf(destination.getId())).isEqualByComparingTo(money("125.5000"));
        assertThat(ledgerRepository.count())
                .as("the replay wrote no new ledger entries")
                .isEqualTo(ledgerRowsAfterFirst);

        assertLedgerReconciles();
    }

    @Test
    @DisplayName("A replayed key returns the original balances even after later transfers")
    void replayReportsHistoricalBalancesNotCurrentOnes() {
        Account source = accountWithBalance(money("500.0000"));
        Account destination = accountWithBalance(money("0.0000"));

        String key = "historical-key";
        MovementResult first = transferService.transferAsSystem(key, source.getId(), destination.getId(), money("100.0000"));

        // Move more money through the same accounts under a different key.
        transferService.transferAsSystem("unrelated-key", source.getId(), destination.getId(), money("50.0000"));
        assertThat(balanceOf(source.getId())).isEqualByComparingTo(money("350.0000"));

        MovementResult replay = transferService.transferAsSystem(key, source.getId(), destination.getId(), money("100.0000"));

        assertThat(replay.sourceBalanceAfter())
                .as("replay reconstructs the original result from ledger balance_after, "
                        + "not from the account's current balance")
                .isEqualByComparingTo(first.sourceBalanceAfter())
                .isEqualByComparingTo(money("400.0000"));
    }

    /**
     * The 12-thread hammer, extended in Phase 2 step 0c to pin down what the 11 losers
     * actually receive.
     *
     * A loser's outcome depends on where the winner had got to, and both possibilities
     * are correct:
     * <ul>
     *   <li>the winner had already committed -> the loser sees COMPLETED and gets the
     *       original result back, flagged as a replay;</li>
     *   <li>the winner was still in flight -> the loser sees a fresh CLAIMED record and
     *       gets {@link IdempotencyConflictException}, which becomes 409.</li>
     * </ul>
     *
     * What must never happen is the third thing: a raw
     * {@link org.springframework.dao.DataIntegrityViolationException} escaping to the
     * caller. That was the Phase 1 behaviour whenever the recovery lookup found a row it
     * could not interpret, and it would surface as a 500 with the constraint name in it.
     * Asserting the exact type of every failure -- rather than just that money moved once
     * -- is what makes that regression impossible to miss.
     */
    @Test
    @DisplayName("Concurrent replays: one winner, and every loser gets 409 or the original result")
    void concurrentReplaysMoveMoneyOnce() throws Exception {
        Account source = accountWithBalance(money("1000.0000"));
        Account destination = accountWithBalance(money("0.0000"));

        long ledgerRowsBefore = ledgerRepository.count();
        String key = "hammered-key";
        BigDecimal amount = money("300.0000");

        int attempts = 12;
        List<MovementResult> results = Collections.synchronizedList(new ArrayList<>());
        List<Runnable> tasks = new ArrayList<>();
        for (int i = 0; i < attempts; i++) {
            tasks.add(() -> results.add(
                    transferService.transferAsSystem(key, source.getId(), destination.getId(), amount)));
        }

        List<Throwable> failures = runConcurrently(8, tasks);

        assertThat(results.size() + failures.size())
                .as("every attempt produced exactly one outcome")
                .isEqualTo(attempts);

        // Every failure is the in-progress conflict -- never a duplicate-key leak, never
        // a NullPointerException from a half-resolved replay.
        assertThat(failures)
                .as("the only acceptable failure is a 409-mapped idempotency conflict")
                .allSatisfy(t -> assertThat(t).isInstanceOf(IdempotencyConflictException.class));

        List<MovementResult> executed = results.stream().filter(r -> !r.replayed()).toList();
        assertThat(executed)
                .as("exactly one caller executed the transfer")
                .hasSize(1);

        assertThat(results.stream().map(MovementResult::transferId).distinct())
                .as("every caller that got a result saw the same movement")
                .hasSize(1);

        // The losers split between the two legitimate outcomes; the split varies by
        // timing, but the total must account for all 11 of them.
        long replays = results.size() - 1;
        assertThat(replays + failures.size())
                .as("all 11 losers either replayed the original or were told it is in progress")
                .isEqualTo(attempts - 1);

        assertThat(balanceOf(source.getId()))
                .as("money moved once, not %d times", attempts)
                .isEqualByComparingTo(money("700.0000"));
        assertThat(balanceOf(destination.getId())).isEqualByComparingTo(money("300.0000"));

        assertThat(ledgerRepository.count())
                .as("one movement means exactly one debit and one credit")
                .isEqualTo(ledgerRowsBefore + 2);

        assertThat(transferRequestRepository.findScopedByIdempotencyKey(null, key))
                .get()
                .satisfies(claim -> assertThat(claim.getStatus()).isEqualTo(MovementStatus.COMPLETED));

        assertLedgerReconciles();
    }
}

