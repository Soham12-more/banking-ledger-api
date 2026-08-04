package com.example.banking;

import com.example.banking.domain.Customer;
import com.example.banking.domain.Role;
import com.example.banking.repo.CustomerRepository;
import com.example.banking.security.JwtService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 2, step 1: the security core.
 */
@AutoConfigureMockMvc
class AuthenticationTest extends AbstractIntegrationTest {

    private static final String PASSWORD = "correct-horse-battery-staple";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private CustomerRepository customerRepository;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    @DisplayName("Valid credentials return a token whose subject is the customer's external id")
    void loginIssuesUsableToken() throws Exception {
        Customer customer = customerWithPassword(Role.CUSTOMER);

        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(customer.getEmail(), PASSWORD)))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        String token = body.get("accessToken").asText();

        assertThat(body.get("tokenType").asText()).isEqualTo("Bearer");
        assertThat(body.get("expiresInSeconds").asLong()).isEqualTo(900L);

        assertThat(jwtService.verifyAndExtractSubject(token))
                .as("the issued token verifies and identifies the customer by external id")
                .contains(customer.getExternalId());

        // The response must not echo the account back -- see LoginResponse.
        assertThat(body.has("email")).isFalse();
        assertThat(body.has("role")).isFalse();
        assertThat(body.has("customerId")).isFalse();
    }

    /**
     * The enumeration test. If these two responses differ in any way -- status, body,
     * problem type -- an attacker can confirm which email addresses have accounts here
     * without guessing a single password.
     */
    @Test
    @DisplayName("Unknown email and wrong password produce byte-identical responses")
    void loginFailuresAreIndistinguishable() throws Exception {
        Customer existing = customerWithPassword(Role.CUSTOMER);

        MvcResult wrongPassword = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(existing.getEmail(), "not-the-password")))
                .andExpect(status().isUnauthorized())
                .andReturn();

        MvcResult unknownEmail = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody("nobody-" + UUID.randomUUID() + "@example.test", PASSWORD)))
                .andExpect(status().isUnauthorized())
                .andReturn();

        assertThat(unknownEmail.getResponse().getContentAsString())
                .as("an unknown account must be indistinguishable from a wrong password")
                .isEqualTo(wrongPassword.getResponse().getContentAsString());
        assertThat(unknownEmail.getResponse().getStatus())
                .isEqualTo(wrongPassword.getResponse().getStatus());

        // And the body must not name the account either way.
        assertThat(wrongPassword.getResponse().getContentAsString())
                .doesNotContain(existing.getEmail());
    }

    @Test
    @DisplayName("A disabled customer cannot log in, and cannot tell that is why")
    void disabledCustomerCannotLogIn() throws Exception {
        Customer customer = customerWithPassword(Role.CUSTOMER);
        customer.setEnabled(false);
        customerRepository.save(customer);

        MvcResult disabled = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(customer.getEmail(), PASSWORD)))
                .andExpect(status().isUnauthorized())
                .andReturn();

        MvcResult unknown = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody("nobody-" + UUID.randomUUID() + "@example.test", PASSWORD)))
                .andReturn();

        assertThat(disabled.getResponse().getContentAsString())
                .as("a disabled account looks exactly like a nonexistent one")
                .isEqualTo(unknown.getResponse().getContentAsString());
    }

    @Test
    @DisplayName("A TELLER can log in and gets a token")
    void tellerCanLogIn() throws Exception {
        Customer teller = customerWithPassword(Role.TELLER);

        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(teller.getEmail(), PASSWORD)))
                .andExpect(status().isOk())
                .andReturn();

        String token = objectMapper.readTree(result.getResponse().getContentAsString())
                .get("accessToken").asText();
        assertThat(jwtService.verifyAndExtractSubject(token)).contains(teller.getExternalId());
    }

    /**
     * The SYSTEM pseudo-customer owns the bank's cash account, so a token for it could
     * move money out of the bank's own balance. It is seeded disabled and excluded by
     * role; this asserts the door is shut even with a valid-looking password set.
     */
    @Test
    @DisplayName("The SYSTEM pseudo-customer can never authenticate")
    void systemCustomerCannotLogIn() throws Exception {
        Customer system = customerRepository.findByEmail("system@bank.internal").orElseThrow();
        system.setPasswordHash(passwordEncoder.encode(PASSWORD));
        customerRepository.save(system);

        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody("system@bank.internal", PASSWORD)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("A protected endpoint rejects a request with no token")
    void protectedEndpointRequiresToken() throws Exception {
        mockMvc.perform(get("/api/v1/accounts/1"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("A tampered signature is rejected")
    void tamperedTokenIsRejected() throws Exception {
        Customer customer = customerWithPassword(Role.CUSTOMER);
        var issued = jwtService.issue(customer, java.time.Instant.now());

        // Flip the last character of the signature segment.
        String token = issued.token();
        char last = token.charAt(token.length() - 1);
        String tampered = token.substring(0, token.length() - 1) + (last == 'A' ? 'B' : 'A');

        assertThat(jwtService.verifyAndExtractSubject(tampered))
                .as("a token whose signature does not verify yields no subject")
                .isEmpty();

        mockMvc.perform(get("/api/v1/accounts/1").header("Authorization", "Bearer " + tampered))
                .andExpect(status().isUnauthorized());
    }

    /**
     * The check that makes bearer tokens tolerable: revocation must not wait for expiry.
     * The token below is signed, unexpired and structurally perfect -- only the database
     * says the account is gone.
     */
    @Test
    @DisplayName("A valid, unexpired token for a disabled customer is rejected")
    void tokenForDisabledCustomerIsRejected() throws Exception {
        Customer customer = customerWithPassword(Role.CUSTOMER);
        var account = accountService.openAccount(customer.getId(), "USD");
        var issued = jwtService.issue(customer, java.time.Instant.now());

        // Works: signed, unexpired, and the customer owns this account.
        mockMvc.perform(get("/api/v1/accounts/" + account.getId())
                        .header("Authorization", "Bearer " + issued.token()))
                .andExpect(status().isOk());

        customer.setEnabled(false);
        customerRepository.save(customer);

        // The very same token stops working the moment the account is disabled -- 401,
        // not 403, because the request is no longer authenticated at all.
        mockMvc.perform(get("/api/v1/accounts/" + account.getId())
                        .header("Authorization", "Bearer " + issued.token()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("An expired token is rejected")
    void expiredTokenIsRejected() throws Exception {
        Customer customer = customerWithPassword(Role.CUSTOMER);

        // Issue as of an hour ago; the 15-minute TTL puts expiry well in the past.
        var issued = jwtService.issue(customer, java.time.Instant.now().minusSeconds(3600));

        assertThat(jwtService.verifyAndExtractSubject(issued.token())).isEmpty();

        mockMvc.perform(get("/api/v1/accounts/1").header("Authorization", "Bearer " + issued.token()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("Passwords are stored as BCrypt hashes, never in the clear")
    void passwordsAreHashed() {
        Customer customer = customerWithPassword(Role.CUSTOMER);

        String stored = customerRepository.findById(customer.getId()).orElseThrow().getPasswordHash();

        assertThat(stored).doesNotContain(PASSWORD);
        assertThat(stored).startsWith("$2a$");
        assertThat(passwordEncoder.matches(PASSWORD, stored)).isTrue();
    }

    private Customer customerWithPassword(Role role) {
        return accountService.createCustomer(
                "Auth Test " + UUID.randomUUID(),
                UUID.randomUUID() + "@example.test",
                passwordEncoder.encode(PASSWORD),
                role);
    }

    private String loginBody(String email, String password) throws Exception {
        return objectMapper.writeValueAsString(
                java.util.Map.of("email", email, "password", password));
    }
}
