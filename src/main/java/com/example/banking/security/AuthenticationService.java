package com.example.banking.security;

import com.example.banking.domain.Customer;
import com.example.banking.domain.Role;
import com.example.banking.exception.InvalidCredentialsException;
import com.example.banking.repo.CustomerRepository;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
public class AuthenticationService {

    private final CustomerRepository customers;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    /**
     * A real BCrypt hash of a random string, generated once at startup.
     *
     * Exists purely so that {@link #login} can perform a password comparison even when no
     * customer matched. See the timing note there. It is generated rather than hardcoded
     * so there is no password hash literal in the source, and so it automatically tracks
     * whatever cost factor the encoder is configured with -- a hardcoded hash at strength
     * 10 would stop equalising timing the day someone raises the encoder to 12.
     */
    private final String decoyHash;

    public AuthenticationService(CustomerRepository customers,
                                 PasswordEncoder passwordEncoder,
                                 JwtService jwtService) {
        this.customers = customers;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.decoyHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    /**
     * Authenticates and issues an access token.
     *
     * <p>Every failure path throws the same {@link InvalidCredentialsException} with the
     * same message, so the response is byte-identical whether the email is unknown, the
     * password is wrong, or the account is disabled.
     *
     * <p>Identical responses are not sufficient on their own. The obvious implementation
     * returns early when no customer is found, skipping the BCrypt comparison -- and
     * BCrypt is deliberately slow, so "no such user" would come back in microseconds
     * while "wrong password" took tens of milliseconds. That difference is trivially
     * measurable over a few requests and leaks exactly what the identical message was
     * meant to hide. Hashing against {@link #decoyHash} when there is no match makes both
     * paths do the same work.
     */
    @Transactional(readOnly = true)
    public JwtService.IssuedToken login(String email, String rawPassword) {
        Optional<Customer> found = customers.findByEmail(email);

        String hashToCheck = found.map(Customer::getPasswordHash).orElse(decoyHash);
        boolean passwordMatches = passwordEncoder.matches(rawPassword, hashToCheck);

        Customer customer = found
                .filter(c -> passwordMatches)
                .filter(Customer::isEnabled)
                // The SYSTEM pseudo-customer owns the bank's cash account. It has no real
                // password, but excluding it explicitly means it can never authenticate
                // even if one were somehow set.
                .filter(c -> c.getRole() != Role.SYSTEM)
                .orElseThrow(InvalidCredentialsException::new);

        return jwtService.issue(customer, Instant.now());
    }
}
