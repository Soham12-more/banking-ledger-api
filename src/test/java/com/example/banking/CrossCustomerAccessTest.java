package com.example.banking;

import com.example.banking.domain.Account;
import com.example.banking.domain.Customer;
import com.example.banking.domain.Role;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Test 5, promised in Phase 1 and enabled here now that the controllers and the
 * authorization rules exist.
 *
 * <p>Deliberately driven over HTTP rather than against the service layer. A service-level
 * assertion would prove that some Java code compares two customer ids; it would pass
 * unchanged if {@code @EnableMethodSecurity} were missing, if the {@code @PreAuthorize}
 * expression referenced the wrong parameter, or if the security filter chain were
 * misconfigured -- which are the ways this actually breaks.
 */
class CrossCustomerAccessTest extends AbstractApiTest {

    @Test
    @DisplayName("A CUSTOMER gets 403 on another customer's account")
    void customerCannotReadAnotherCustomersAccount() throws Exception {
        Customer alice = customer(Role.CUSTOMER);
        Customer bob = customer(Role.CUSTOMER);
        Account bobsAccount = accountService.openAccount(bob.getId(), "USD");

        mockMvc.perform(get("/api/v1/accounts/" + bobsAccount.getId())
                        .header("Authorization", bearer(alice)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.type").value("https://banking.example/problems/access-denied"));
    }

    @Test
    @DisplayName("Every account-scoped read is refused consistently")
    void allAccountScopedReadsAreRefused() throws Exception {
        Customer alice = customer(Role.CUSTOMER);
        Customer bob = customer(Role.CUSTOMER);
        Account bobsAccount = accountService.openAccount(bob.getId(), "USD");
        String id = String.valueOf(bobsAccount.getId());

        for (String path : new String[]{
                "/api/v1/accounts/" + id,
                "/api/v1/accounts/" + id + "/balance",
                "/api/v1/accounts/" + id + "/statement"}) {

            mockMvc.perform(get(path).header("Authorization", bearer(alice)))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    @DisplayName("A CUSTOMER can read their own account")
    void customerCanReadOwnAccount() throws Exception {
        Customer alice = customer(Role.CUSTOMER);
        Account account = accountService.openAccount(alice.getId(), "USD");

        mockMvc.perform(get("/api/v1/accounts/" + account.getId())
                        .header("Authorization", bearer(alice)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(account.getId()));
    }

    @Test
    @DisplayName("A TELLER can read any customer's account")
    void tellerCanReadAnyAccount() throws Exception {
        Customer teller = customer(Role.TELLER);
        Customer bob = customer(Role.CUSTOMER);
        Account bobsAccount = accountService.openAccount(bob.getId(), "USD");

        mockMvc.perform(get("/api/v1/accounts/" + bobsAccount.getId())
                        .header("Authorization", bearer(teller)))
                .andExpect(status().isOk());
    }

    /**
     * The enumeration consequence of choosing 403 over 404, made explicit.
     *
     * For a CUSTOMER the ownership predicate cannot tell "someone else's account" from
     * "no such account" -- both simply fail to match -- so both answer 403 and the
     * distinction the 404 choice was meant to hide never appears. A TELLER, who is
     * entitled to know, gets an honest 404.
     */
    @Test
    @DisplayName("A CUSTOMER cannot distinguish a missing account from someone else's")
    void customerCannotEnumerateAccounts() throws Exception {
        Customer alice = customer(Role.CUSTOMER);
        Customer bob = customer(Role.CUSTOMER);
        Account bobsAccount = accountService.openAccount(bob.getId(), "USD");
        long missingId = bobsAccount.getId() + 999_999L;

        var existsButNotMine = mockMvc.perform(get("/api/v1/accounts/" + bobsAccount.getId())
                        .header("Authorization", bearer(alice)))
                .andExpect(status().isForbidden())
                .andReturn();

        var doesNotExist = mockMvc.perform(get("/api/v1/accounts/" + missingId)
                        .header("Authorization", bearer(alice)))
                .andExpect(status().isForbidden())
                .andReturn();

        // Compared field by field rather than as whole strings, because RFC 7807's
        // "instance" echoes the request URI and so necessarily differs between two
        // different paths. That is not a leak -- it repeats back only what the caller
        // already sent. Everything that could distinguish the two cases must match.
        var missing = objectMapper.readTree(doesNotExist.getResponse().getContentAsString());
        var forbidden = objectMapper.readTree(existsButNotMine.getResponse().getContentAsString());

        for (String field : new String[]{"type", "title", "status", "detail"}) {
            assertThat(missing.get(field))
                    .as("an account that exists and one that does not must look identical "
                            + "to a customer (field: %s)", field)
                    .isEqualTo(forbidden.get(field));
        }
        assertThat(missing.has("accountId")).isFalse();
        assertThat(missing.toString()).doesNotContain("not found", "does not exist");

        // A teller gets the accurate answer, because the ownership predicate is never
        // consulted for them.
        Customer teller = customer(Role.TELLER);
        mockMvc.perform(get("/api/v1/accounts/" + missingId).header("Authorization", bearer(teller)))
                .andExpect(status().isNotFound());
    }
}
