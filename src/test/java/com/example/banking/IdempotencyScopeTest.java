package com.example.banking;

import com.example.banking.domain.Account;
import com.example.banking.domain.Customer;
import com.example.banking.domain.Role;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 2, step 2 item 3: idempotency keys are scoped to the authenticated caller.
 *
 * Under the old global UNIQUE(idempotency_key), the key namespace was shared by the whole
 * bank. Clients pick their own keys and many pick predictable ones -- "transfer-1", an
 * invoice number, a per-client counter -- so the first customer to use a string owned it
 * forever and everyone else's attempt collided with a movement that was not theirs.
 */
class IdempotencyScopeTest extends AbstractApiTest {

    private static final String SHARED_KEY = "transfer-1";

    @Test
    @DisplayName("Two customers can use the same key string and both succeed")
    void sameKeyStringInDifferentScopesBothSucceed() throws Exception {
        Customer alice = customer(Role.CUSTOMER);
        Customer bob = customer(Role.CUSTOMER);
        Account alices = fundedAccount(alice, "500.0000");
        Account bobs = fundedAccount(bob, "500.0000");
        Account payee = fundedAccount(customer(Role.CUSTOMER), "0.0000");

        mockMvc.perform(transferRequest(alice, SHARED_KEY, alices, payee, "100.0000"))
                .andExpect(status().isOk());
        mockMvc.perform(transferRequest(bob, SHARED_KEY, bobs, payee, "200.0000"))
                .andExpect(status().isOk());

        assertThat(balanceOf(alices.getId())).isEqualByComparingTo(money("400.0000"));
        assertThat(balanceOf(bobs.getId())).isEqualByComparingTo(money("300.0000"));
        assertThat(balanceOf(payee.getId()))
                .as("both transfers landed; neither was swallowed as a replay of the other")
                .isEqualByComparingTo(money("300.0000"));

        // Two distinct claims, same key string, different scopes.
        assertThat(transferRequestRepository.findScopedByIdempotencyKey(alice.getId(), SHARED_KEY)).isPresent();
        assertThat(transferRequestRepository.findScopedByIdempotencyKey(bob.getId(), SHARED_KEY)).isPresent();
        assertThat(transferRequestRepository.findScopedByIdempotencyKey(alice.getId(), SHARED_KEY).orElseThrow().getId())
                .isNotEqualTo(transferRequestRepository.findScopedByIdempotencyKey(bob.getId(), SHARED_KEY).orElseThrow().getId());

        assertLedgerReconciles();
    }

    /**
     * The same collision under contention. Sequentially the two claims are simply
     * different rows; concurrently they race on the unique index, and a
     * still-global constraint would show up here as one caller getting a 409 or a 422 for
     * a key the other one happened to use first.
     */
    @Test
    @DisplayName("Two customers using one key string concurrently both succeed")
    void sameKeyStringConcurrentlyInDifferentScopes() throws Exception {
        int callers = 10;
        List<Customer> customers = new ArrayList<>();
        List<Account> sources = new ArrayList<>();
        Account payee = fundedAccount(customer(Role.CUSTOMER), "0.0000");

        for (int i = 0; i < callers; i++) {
            Customer c = customer(Role.CUSTOMER);
            customers.add(c);
            sources.add(fundedAccount(c, "100.0000"));
        }

        List<Integer> failedIndexes = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Runnable> tasks = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            int index = i;
            tasks.add(() -> {
                try {
                    mockMvc.perform(transferRequest(
                                    customers.get(index), SHARED_KEY, sources.get(index), payee, "25.0000"))
                            .andExpect(status().isOk());
                } catch (Exception e) {
                    failedIndexes.add(index);
                    throw new RuntimeException(e);
                }
            });
        }

        List<Throwable> failures = runConcurrently(8, tasks);

        assertThat(failures)
                .as("each caller's key lives in its own scope, so none of them collide")
                .isEmpty();
        assertThat(failedIndexes).isEmpty();

        assertThat(balanceOf(payee.getId()))
                .as("all %d transfers landed", callers)
                .isEqualByComparingTo(money("25.0000").multiply(BigDecimal.valueOf(callers)));

        assertLedgerReconciles();
    }

    /**
     * Scoping must not weaken idempotency WITHIN a scope -- otherwise it would have traded
     * one bug for a worse one.
     */
    @Test
    @DisplayName("Replaying a key within one caller's own scope still returns the original")
    void sameKeyWithinOneScopeStillReplays() throws Exception {
        Customer alice = customer(Role.CUSTOMER);
        Account alices = fundedAccount(alice, "500.0000");
        Account payee = fundedAccount(customer(Role.CUSTOMER), "0.0000");

        mockMvc.perform(transferRequest(alice, SHARED_KEY, alices, payee, "100.0000"))
                .andExpect(status().isOk());
        mockMvc.perform(transferRequest(alice, SHARED_KEY, alices, payee, "100.0000"))
                .andExpect(status().isOk());

        assertThat(balanceOf(alices.getId()))
                .as("the second call replayed rather than moving money again")
                .isEqualByComparingTo(money("400.0000"));

        assertLedgerReconciles();
    }

    /**
     * A caller cannot reach into another caller's scope even by guessing the key, because
     * the lookup is keyed on the principal from the token. Alice replaying Bob's key gets
     * a fresh movement in her OWN scope, never a view of his.
     */
    @Test
    @DisplayName("One caller cannot observe or replay another's claim by guessing the key")
    void keyGuessingDoesNotCrossScopes() throws Exception {
        Customer alice = customer(Role.CUSTOMER);
        Customer bob = customer(Role.CUSTOMER);
        Account alices = fundedAccount(alice, "500.0000");
        Account bobs = fundedAccount(bob, "500.0000");
        Account payee = fundedAccount(customer(Role.CUSTOMER), "0.0000");

        mockMvc.perform(transferRequest(bob, SHARED_KEY, bobs, payee, "200.0000"))
                .andExpect(status().isOk());

        Long bobsMovementId = transferRequestRepository
                .findScopedByIdempotencyKey(bob.getId(), SHARED_KEY).orElseThrow().getId();

        mockMvc.perform(transferRequest(alice, SHARED_KEY, alices, payee, "100.0000"))
                .andExpect(status().isOk());

        Long alicesMovementId = transferRequestRepository
                .findScopedByIdempotencyKey(alice.getId(), SHARED_KEY).orElseThrow().getId();

        assertThat(alicesMovementId)
                .as("Alice got her own movement, not a replay of Bob's")
                .isNotEqualTo(bobsMovementId);
        assertThat(balanceOf(alices.getId())).isEqualByComparingTo(money("400.0000"));

        assertLedgerReconciles();
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder transferRequest(
            Customer caller, String key, Account source, Account destination, String amount) throws Exception {

        return post("/api/v1/transfers")
                .header("Authorization", bearer(caller))
                .header("Idempotency-Key", key)
                .contentType("application/json")
                .content(json(Map.of(
                        "sourceAccountId", source.getId(),
                        "destinationAccountId", destination.getId(),
                        "amount", amount)));
    }

    private Account fundedAccount(Customer owner, String amount) {
        Account account = accountService.openAccount(owner.getId(), "USD");
        BigDecimal funds = money(amount);
        if (funds.signum() > 0) {
            transferService.depositAsSystem("seed-" + UUID.randomUUID(), account.getId(), funds);
        }
        return accountRepository.findById(account.getId()).orElseThrow();
    }
}
