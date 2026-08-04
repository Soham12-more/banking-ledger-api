package com.example.banking.web;

import com.example.banking.domain.Account;
import com.example.banking.domain.LedgerEntry;
import com.example.banking.security.AuthenticatedCustomer;
import com.example.banking.service.AccountService;
import com.example.banking.service.MovementResult;
import com.example.banking.service.TransferService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;

/**
 * Account-scoped endpoints.
 *
 * <p>Every method carries the same authorization rule: a TELLER may act on any account, a
 * CUSTOMER only on their own. It is stated as an annotation on each method rather than
 * checked inside the bodies -- see {@link com.example.banking.security.AccountOwnership}
 * for why that difference matters.
 *
 * <p><b>403, not 404, for an account you do not own.</b> The alternative -- answering 404
 * so that "not yours" is indistinguishable from "does not exist" -- was considered and
 * rejected, because it buys less here than it appears to. {@code POST /transfers} must
 * accept arbitrary destination account ids for payments to work at all, so account
 * existence is already probeable through that endpoint no matter what these return.
 * Paying for that with a status code that misdescribes the situation on every read is a
 * bad trade.
 *
 * <p>Note what falls out of the choice anyway: for a CUSTOMER the ownership predicate
 * fails identically for "someone else's account" and "no such account", so both produce
 * 403 and the enumeration distinction never appears. Only a TELLER -- who is authorised to
 * know -- can tell a missing account from an existing one, via a genuine 404.
 */
@RestController
@RequestMapping("/api/v1/accounts")
public class AccountController {

    private final AccountService accountService;
    private final TransferService transferService;

    public AccountController(AccountService accountService, TransferService transferService) {
        this.accountService = accountService;
        this.transferService = transferService;
    }

    /**
     * A TELLER may open an account for anyone; a CUSTOMER only for themselves. The
     * expression compares against the principal rather than trusting the body, so
     * supplying someone else's customerId is a 403 rather than a way to create accounts
     * under another name.
     */
    @PostMapping
    @PreAuthorize("hasRole('TELLER') or #request.customerId == authentication.principal.customerId")
    @ResponseStatus(HttpStatus.CREATED)
    public AccountResponse openAccount(@Valid @RequestBody OpenAccountRequest request) {
        Account account = accountService.openAccount(request.customerId(), request.currency());
        return AccountResponse.from(account);
    }

    @GetMapping("/{accountId}")
    @PreAuthorize("hasRole('TELLER') or @accountOwnership.isOwner(#accountId, authentication)")
    public AccountResponse getAccount(@PathVariable Long accountId) {
        return AccountResponse.from(accountService.getAccount(accountId));
    }

    @GetMapping("/{accountId}/balance")
    @PreAuthorize("hasRole('TELLER') or @accountOwnership.isOwner(#accountId, authentication)")
    public BalanceResponse getBalance(@PathVariable Long accountId) {
        Account account = accountService.getAccount(accountId);
        return new BalanceResponse(account.getId(), account.getBalance(), account.getCurrency());
    }

    @GetMapping("/{accountId}/statement")
    @PreAuthorize("hasRole('TELLER') or @accountOwnership.isOwner(#accountId, authentication)")
    public StatementResponse getStatement(@PathVariable Long accountId,
                                          @RequestParam(defaultValue = "0") int page,
                                          @RequestParam(defaultValue = "20") int size) {

        // Cap the page size: an uncapped `size` lets one request pull an account's entire
        // history into memory and serialise it.
        Page<LedgerEntry> entries = accountService.getStatement(
                accountId, PageRequest.of(page, Math.min(size, 100)));

        return new StatementResponse(
                accountId,
                entries.getContent().stream().map(LedgerEntryResponse::from).toList(),
                entries.getNumber(),
                entries.getSize(),
                entries.getTotalElements(),
                entries.getTotalPages());
    }

    @PostMapping("/{accountId}/deposits")
    @PreAuthorize("hasRole('TELLER') or @accountOwnership.isOwner(#accountId, authentication)")
    public MovementResponse deposit(@PathVariable Long accountId,
                                    @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                    @Valid @RequestBody AmountRequest request,
                                    @AuthenticationPrincipal AuthenticatedCustomer principal) {

        MovementResult result = transferService.deposit(
                principal.customerId(), idempotencyKey, accountId, request.amount());
        return MovementResponse.from(result);
    }

    @PostMapping("/{accountId}/withdrawals")
    @PreAuthorize("hasRole('TELLER') or @accountOwnership.isOwner(#accountId, authentication)")
    public MovementResponse withdraw(@PathVariable Long accountId,
                                     @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                     @Valid @RequestBody AmountRequest request,
                                     @AuthenticationPrincipal AuthenticatedCustomer principal) {

        MovementResult result = transferService.withdraw(
                principal.customerId(), idempotencyKey, accountId, request.amount());
        return MovementResponse.from(result);
    }

    // --- request / response shapes -------------------------------------------------

    public record OpenAccountRequest(
            @NotNull Long customerId,
            @NotBlank @Size(min = 3, max = 3) String currency) {
    }

    public record AmountRequest(@NotNull @Positive BigDecimal amount) {
    }

    public record AccountResponse(Long id, String accountNumber, Long customerId,
                                  String currency, BigDecimal balance, String status) {

        static AccountResponse from(Account account) {
            return new AccountResponse(account.getId(), account.getAccountNumber(),
                    account.getCustomerId(), account.getCurrency(), account.getBalance(),
                    account.getStatus().name());
        }
    }

    public record BalanceResponse(Long accountId, BigDecimal balance, String currency) {
    }

    public record LedgerEntryResponse(Long id, Long transferId, String direction,
                                      BigDecimal amount, BigDecimal balanceAfter,
                                      java.time.Instant createdAt) {

        static LedgerEntryResponse from(LedgerEntry entry) {
            return new LedgerEntryResponse(entry.getId(), entry.getTransferId(),
                    entry.getDirection().name(), entry.getAmount(), entry.getBalanceAfter(),
                    entry.getCreatedAt());
        }
    }

    public record StatementResponse(Long accountId, List<LedgerEntryResponse> entries,
                                    int page, int size, long totalEntries, int totalPages) {
    }
}
