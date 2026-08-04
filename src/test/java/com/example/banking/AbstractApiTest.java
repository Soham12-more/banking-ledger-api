package com.example.banking;

import com.example.banking.domain.Customer;
import com.example.banking.domain.Role;
import com.example.banking.security.JwtService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.UUID;

/**
 * Base for tests that exercise the API over HTTP.
 *
 * Authorization is only meaningful end to end: the {@code @PreAuthorize} expression, the
 * method security interceptor, the JWT filter and the exception translation all have to
 * line up, and a service-level test would pass with any one of them broken or absent.
 */
@AutoConfigureMockMvc
public abstract class AbstractApiTest extends AbstractIntegrationTest {

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected ObjectMapper objectMapper;

    @Autowired
    protected PasswordEncoder passwordEncoder;

    @Autowired
    protected JwtService jwtService;

    protected Customer customer(Role role) {
        return accountService.createCustomer(
                "API Test " + UUID.randomUUID(),
                UUID.randomUUID() + "@example.test",
                passwordEncoder.encode("irrelevant-for-these-tests"),
                role);
    }

    /** A real signed token for this customer -- the tests go through the filter, not around it. */
    protected String bearer(Customer customer) {
        return "Bearer " + jwtService.issue(customer, Instant.now()).token();
    }

    protected String json(Object value) throws Exception {
        return objectMapper.writeValueAsString(value);
    }
}
