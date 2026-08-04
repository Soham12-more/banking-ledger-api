package com.example.banking.security;

import com.example.banking.domain.Role;

import java.util.UUID;

/**
 * The authenticated principal.
 *
 * Carries the internal customer id so the ownership check in Step 2 can compare against
 * {@code account.customer_id} without another lookup, and the external id because that is
 * what the token and the API speak in.
 */
public record AuthenticatedCustomer(Long customerId, UUID externalId, String email, Role role) {

    public boolean isTeller() {
        return role == Role.TELLER;
    }
}
