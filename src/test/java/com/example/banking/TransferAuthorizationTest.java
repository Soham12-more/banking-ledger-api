package com.example.banking;

import com.example.banking.domain.Account;
import com.example.banking.domain.Customer;
import com.example.banking.domain.Role;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 2, step 2: authorization on the money-moving endpoint.
 *
 * POST /transfers takes its account ids in the request BODY, so the ownership rule has to
 * reference {@code #request.sourceAccountId} rather than a path variable, and it has to
 * check the SOURCE only. Both halves of that are tested here in both directions, because
 * each has an opposite and plausible-looking failure: checking the wrong field silently
 * guards nothing, and checking both sides silently breaks every legitimate payment.
 */
class TransferAuthorizationTest extends AbstractApiTest {

    /** The attack the source-side check exists to stop. */
    @Test
    @DisplayName("CUSTOMER transferring FROM an account they do not own is 403")
    void customerCannotTransferFromUnownedAccount() throws Exception {
        Customer alice = customer(Role.CUSTOMER);
        Customer bob = customer(Role.CUSTOMER);

        Account alicesAccount = fundedAccount(alice, "100.0000");
        Account bobsAccount = fundedAccount(bob, "5000.0000");

        long claimsBefore = transferRequestRepository.count();
        long ledgerBefore = ledgerRepository.count();

        mockMvc.perform(post("/api/v1/transfers")
                        .header("Authorization", bearer(alice))
                        .header("Idempotency-Key", "alice-steals-from-bob")
                        .contentType("application/json")
                        .content(json(Map.of(
                                "sourceAccountId", bobsAccount.getId(),
                                "destinationAccountId", alicesAccount.getId(),
                                "amount", "5000.0000"))))
                .andExpect(status().isForbidden());

        assertThat(balanceOf(bobsAccount.getId()))
                .as("Bob's money is untouched")
                .isEqualByComparingTo(money("5000.0000"));

        // Step 2 item 6: ownership is checked BEFORE anything happens. @PreAuthorize runs
        // ahead of the method body, so the refused request never reaches the service --
        // no idempotency key is claimed and no account row is locked. If the check had
        // been an if-statement inside the controller or, worse, inside the executor, a
        // claim would exist here even though the transfer was refused.
        assertThat(transferRequestRepository.count())
                .as("no idempotency claim was staked for a refused transfer")
                .isEqualTo(claimsBefore);
        assertThat(ledgerRepository.count()).isEqualTo(ledgerBefore);

        assertLedgerReconciles();
    }

    /**
     * The opposite mistake, and the more damaging one in practice: requiring ownership of
     * the DESTINATION too. That would compile, pass a naive "unauthorised access is
     * blocked" test, and break every payment anyone ever makes to another person.
     */
    @Test
    @DisplayName("CUSTOMER transferring INTO an account they do not own succeeds")
    void customerCanTransferIntoUnownedAccount() throws Exception {
        Customer alice = customer(Role.CUSTOMER);
        Customer bob = customer(Role.CUSTOMER);

        Account alicesAccount = fundedAccount(alice, "500.0000");
        Account bobsAccount = fundedAccount(bob, "0.0000");

        mockMvc.perform(post("/api/v1/transfers")
                        .header("Authorization", bearer(alice))
                        .header("Idempotency-Key", "alice-pays-bob")
                        .contentType("application/json")
                        .content(json(Map.of(
                                "sourceAccountId", alicesAccount.getId(),
                                "destinationAccountId", bobsAccount.getId(),
                                "amount", "120.0000"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.replayed").value(false));

        assertThat(balanceOf(alicesAccount.getId())).isEqualByComparingTo(money("380.0000"));
        assertThat(balanceOf(bobsAccount.getId()))
                .as("paying someone you do not own an account for is the whole point")
                .isEqualByComparingTo(money("120.0000"));

        assertLedgerReconciles();
    }

    @Test
    @DisplayName("TELLER may transfer from and into any account")
    void tellerMayMoveMoneyBetweenAnyAccounts() throws Exception {
        Customer teller = customer(Role.TELLER);
        Customer alice = customer(Role.CUSTOMER);
        Customer bob = customer(Role.CUSTOMER);

        Account alicesAccount = fundedAccount(alice, "900.0000");
        Account bobsAccount = fundedAccount(bob, "0.0000");

        mockMvc.perform(post("/api/v1/transfers")
                        .header("Authorization", bearer(teller))
                        .header("Idempotency-Key", "teller-moves-money")
                        .contentType("application/json")
                        .content(json(Map.of(
                                "sourceAccountId", alicesAccount.getId(),
                                "destinationAccountId", bobsAccount.getId(),
                                "amount", "300.0000"))))
                .andExpect(status().isOk());

        assertThat(balanceOf(alicesAccount.getId())).isEqualByComparingTo(money("600.0000"));
        assertThat(balanceOf(bobsAccount.getId())).isEqualByComparingTo(money("300.0000"));

        assertLedgerReconciles();
    }

    /** Step 2 item 5: the movement records who actually initiated it. */
    @Test
    @DisplayName("The acting principal is recorded on the movement")
    void actingPrincipalIsRecorded() throws Exception {
        Customer teller = customer(Role.TELLER);
        Customer alice = customer(Role.CUSTOMER);
        Customer bob = customer(Role.CUSTOMER);

        Account alicesAccount = fundedAccount(alice, "400.0000");
        Account bobsAccount = fundedAccount(bob, "0.0000");

        mockMvc.perform(post("/api/v1/transfers")
                        .header("Authorization", bearer(teller))
                        .header("Idempotency-Key", "audited-transfer")
                        .contentType("application/json")
                        .content(json(Map.of(
                                "sourceAccountId", alicesAccount.getId(),
                                "destinationAccountId", bobsAccount.getId(),
                                "amount", "50.0000"))))
                .andExpect(status().isOk());

        assertThat(transferRequestRepository.findScopedByIdempotencyKey(teller.getId(), "audited-transfer"))
                .get()
                .satisfies(movement -> assertThat(movement.getInitiatedByCustomerId())
                        .as("the teller who moved the money, not the account holder")
                        .isEqualTo(teller.getId()));

        assertThat(transferRequestRepository.findByInitiatedByCustomerIdOrderByIdDesc(teller.getId()))
                .as("the audit access path finds it")
                .hasSize(1);
    }

    @Test
    @DisplayName("An unauthenticated transfer is 401, not 403")
    void unauthenticatedTransferIsUnauthorized() throws Exception {
        Customer alice = customer(Role.CUSTOMER);
        Account alicesAccount = fundedAccount(alice, "100.0000");

        mockMvc.perform(post("/api/v1/transfers")
                        .header("Idempotency-Key", "no-token")
                        .contentType("application/json")
                        .content(json(Map.of(
                                "sourceAccountId", alicesAccount.getId(),
                                "destinationAccountId", alicesAccount.getId() + 1,
                                "amount", "10.0000"))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.type").value("https://banking.example/problems/unauthenticated"));
    }

    @Test
    @DisplayName("A CUSTOMER cannot create customers")
    void customerCannotOnboardCustomers() throws Exception {
        Customer alice = customer(Role.CUSTOMER);

        mockMvc.perform(post("/api/v1/customers")
                        .header("Authorization", bearer(alice))
                        .contentType("application/json")
                        .content(json(Map.of(
                                "fullName", "Mallory",
                                "email", "mallory@example.test",
                                "password", "a-long-enough-password",
                                "role", "TELLER"))))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("A CUSTOMER cannot open an account under someone else's customer id")
    void customerCannotOpenAccountForAnother() throws Exception {
        Customer alice = customer(Role.CUSTOMER);
        Customer bob = customer(Role.CUSTOMER);

        mockMvc.perform(post("/api/v1/accounts")
                        .header("Authorization", bearer(alice))
                        .contentType("application/json")
                        .content(json(Map.of("customerId", bob.getId(), "currency", "USD"))))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/accounts")
                        .header("Authorization", bearer(alice))
                        .contentType("application/json")
                        .content(json(Map.of("customerId", alice.getId(), "currency", "USD"))))
                .andExpect(status().isCreated());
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
