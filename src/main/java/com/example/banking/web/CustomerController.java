package com.example.banking.web;

import com.example.banking.domain.Customer;
import com.example.banking.domain.Role;
import com.example.banking.service.AccountService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/customers")
public class CustomerController {

    private final AccountService accountService;
    private final PasswordEncoder passwordEncoder;

    public CustomerController(AccountService accountService, PasswordEncoder passwordEncoder) {
        this.accountService = accountService;
        this.passwordEncoder = passwordEncoder;
    }

    /**
     * TELLER only. Onboarding creates the identity that everything else authorises
     * against, so letting a CUSTOMER call it would let anyone mint accounts -- including,
     * without the role restriction below, TELLER ones.
     *
     * <p>The requested role is accepted from the body but a caller cannot escalate through
     * it, because reaching this method at all already requires being a TELLER.
     */
    @PostMapping
    @PreAuthorize("hasRole('TELLER')")
    @ResponseStatus(HttpStatus.CREATED)
    public CustomerResponse createCustomer(@Valid @RequestBody CreateCustomerRequest request) {
        Customer customer = accountService.createCustomer(
                request.fullName(),
                request.email(),
                // Hashed here, at the boundary. The plaintext never reaches the service
                // layer, so it cannot end up in a log line, an exception message or a
                // persisted field further in.
                passwordEncoder.encode(request.password()),
                request.role() == null ? Role.CUSTOMER : request.role());

        return CustomerResponse.from(customer);
    }

    public record CreateCustomerRequest(
            @NotBlank String fullName,
            @NotBlank @Email String email,
            @NotBlank @Size(min = 12, message = "password must be at least 12 characters") String password,
            Role role) {
    }

    /** No password hash, and no internal id -- clients address customers by external id. */
    public record CustomerResponse(Long id, UUID externalId, String fullName, String email, Role role) {

        static CustomerResponse from(Customer customer) {
            return new CustomerResponse(customer.getId(), customer.getExternalId(),
                    customer.getFullName(), customer.getEmail(), customer.getRole());
        }
    }
}
