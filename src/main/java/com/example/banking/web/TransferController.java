package com.example.banking.web;

import com.example.banking.security.AuthenticatedCustomer;
import com.example.banking.service.MovementResult;
import com.example.banking.service.TransferService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;

@RestController
@RequestMapping("/api/v1/transfers")
public class TransferController {

    private final TransferService transferService;

    public TransferController(TransferService transferService) {
        this.transferService = transferService;
    }

    /**
     * POST /api/v1/transfers.
     *
     * <h2>Why the expression reads {@code #request.sourceAccountId} and not {@code #accountId}</h2>
     *
     * This endpoint takes its account ids in the BODY, not the path. A rule copied from
     * the account-scoped endpoints -- {@code @accountOwnership.isOwner(#accountId, ...)}
     * -- would reference a parameter that does not exist here. Spring's expression parser
     * resolves the unknown reference to null, {@code isOwner} is written to fail closed on
     * a null id, and the result is an endpoint that refuses everyone rather than one that
     * admits everyone. That is the lucky direction, but it is luck: the same mistake with
     * a predicate that failed open would leave the money-moving endpoint completely
     * unguarded while still looking annotated. The expression must name the field on the
     * request object.
     *
     * <h2>Why only the SOURCE account is checked</h2>
     *
     * Ownership is required on the account money leaves, and deliberately not on the one
     * it arrives at. Paying someone is the entire point of a transfer: a customer must be
     * able to send to an account they do not own, and requiring ownership of the
     * destination would break every real payment while preventing nothing. The asymmetry
     * is the security property -- taking money out needs authority, putting money in does
     * not.
     *
     * <p>An Idempotency-Key header is required. The key is scoped to the authenticated
     * principal, taken from the security context below and never from the body, so one
     * caller cannot stake claims inside another's key namespace.
     */
    @PostMapping
    @PreAuthorize("hasRole('TELLER') or @accountOwnership.isOwner(#request.sourceAccountId, authentication)")
    public ResponseEntity<MovementResponse> transfer(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody TransferRequestBody request,
            @AuthenticationPrincipal AuthenticatedCustomer principal) {

        MovementResult result = transferService.transfer(
                // From the token. Never request.customerId, never a header -- see
                // V5__scope_idempotency_per_caller.sql.
                principal.customerId(),
                idempotencyKey,
                request.sourceAccountId(),
                request.destinationAccountId(),
                request.amount());

        return ResponseEntity.ok(MovementResponse.from(result));
    }

    public record TransferRequestBody(
            @NotNull Long sourceAccountId,
            @NotNull Long destinationAccountId,
            @NotNull @Positive BigDecimal amount) {
    }
}
