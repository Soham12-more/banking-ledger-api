package com.example.banking.security;

import com.example.banking.domain.Customer;
import com.example.banking.domain.Role;
import com.example.banking.repo.CustomerRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Turns a valid {@code Authorization: Bearer <jwt>} header into an authenticated
 * SecurityContext.
 *
 * <p>Three checks, all required:
 * <ol>
 *   <li><b>Signature</b> -- the token was minted by us and has not been altered.</li>
 *   <li><b>Expiry</b> -- verified inside jjwt's parser, so an expired token never reaches
 *       the lookup below.</li>
 *   <li><b>The subject still resolves to an active user</b> -- a database read on every
 *       request.</li>
 * </ol>
 *
 * <p>That third check is the one usually skipped, and skipping it is the reason bearer
 * tokens get a bad reputation. A JWT is self-contained: nothing about the token changes
 * when the account behind it is disabled or deleted. Trusting the claims alone would keep
 * a revoked user authenticated for the remainder of the token's lifetime, and would keep
 * serving a stale role after a demotion. The lookup costs one indexed read and makes
 * revocation take effect on the next request.
 *
 * <p>A missing or invalid token is <b>not</b> an error here -- the filter simply leaves
 * the context unauthenticated and continues down the chain. Rejecting inline would return
 * 401 for endpoints that are meant to be public, such as the login endpoint itself.
 * Deciding what unauthenticated means for a given path belongs to the authorization
 * rules, and the resulting 401 comes from the AuthenticationEntryPoint (Step 3).
 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String HEADER = "Authorization";
    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtService jwtService;
    private final CustomerRepository customers;

    public JwtAuthenticationFilter(JwtService jwtService, CustomerRepository customers) {
        this.jwtService = jwtService;
        this.customers = customers;
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain chain) throws ServletException, IOException {

        bearerToken(request)
                .flatMap(jwtService::verifyAndExtractSubject)
                .flatMap(this::activeCustomer)
                .ifPresent(customer -> authenticate(customer, request));

        chain.doFilter(request, response);
    }

    private Optional<String> bearerToken(HttpServletRequest request) {
        String header = request.getHeader(HEADER);
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            return Optional.empty();
        }
        String token = header.substring(BEARER_PREFIX.length()).trim();
        return token.isEmpty() ? Optional.empty() : Optional.of(token);
    }

    /**
     * Resolves the token's subject to a customer that may still authenticate.
     *
     * SYSTEM is excluded explicitly as well as by its disabled flag. It owns the bank's
     * cash account, so a token for it would be able to move money from the bank's own
     * balance; two independent reasons to reject it is proportionate.
     */
    private Optional<Customer> activeCustomer(UUID externalId) {
        return customers.findByExternalId(externalId)
                .filter(Customer::isEnabled)
                .filter(customer -> customer.getRole() != Role.SYSTEM);
    }

    private void authenticate(Customer customer, HttpServletRequest request) {
        AuthenticatedCustomer principal = new AuthenticatedCustomer(
                customer.getId(), customer.getExternalId(), customer.getEmail(), customer.getRole());

        // Authorities come from the STORED role, not from the token's role claim, so a
        // demotion takes effect on the next request rather than at token expiry.
        var authorities = List.of(new SimpleGrantedAuthority("ROLE_" + customer.getRole().name()));

        var authentication = new UsernamePasswordAuthenticationToken(principal, null, authorities);
        authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));

        SecurityContextHolder.getContext().setAuthentication(authentication);
    }
}
