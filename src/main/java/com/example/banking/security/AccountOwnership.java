package com.example.banking.security;

import com.example.banking.repo.AccountRepository;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The authorization predicate behind {@code @PreAuthorize}, registered under the bean
 * name {@code accountOwnership} so expressions can reference it as
 * {@code @accountOwnership.isOwner(...)}.
 *
 * <p>Enforcing ownership here rather than by filtering inside controllers is what makes
 * the rule auditable. A controller that fetches an account and then checks the owner is
 * one early return away from a leak, and the check is invisible from the method
 * signature; every new endpoint has to remember to repeat it. As an annotation the rule
 * sits where anyone reading the endpoint sees it, and -- decisively -- it runs
 * <b>before the method body</b>. No account is loaded, no lock is taken and no
 * idempotency key is claimed on behalf of a caller who was never allowed to ask.
 */
@Component("accountOwnership")
public class AccountOwnership {

    private final AccountRepository accounts;

    public AccountOwnership(AccountRepository accounts) {
        this.accounts = accounts;
    }

    /**
     * Whether the authenticated principal owns {@code accountId}.
     *
     * <p>Fails closed on every unexpected input: no authentication, an unfamiliar
     * principal type, a null id, or an account that does not exist. The last of those has
     * a useful consequence -- for a CUSTOMER, "this account is not yours" and "this
     * account does not exist" are the same answer, so the 403 that follows leaks nothing
     * about which accounts exist. The distinction only survives for TELLERs, who pass the
     * {@code hasRole('TELLER')} branch without consulting this method and are entitled to
     * an accurate 404.
     */
    @Transactional(readOnly = true)
    public boolean isOwner(Long accountId, Authentication authentication) {
        if (accountId == null || authentication == null || !authentication.isAuthenticated()) {
            return false;
        }
        if (!(authentication.getPrincipal() instanceof AuthenticatedCustomer principal)) {
            return false;
        }

        // Scalar projection, not findById: this runs on every account-scoped request, and
        // it has no business materialising an Account into the persistence context that a
        // later locked read in the same request might then be served from. See the trap
        // note on AccountRepository.findByIdForUpdate.
        return accounts.findOwnerCustomerId(accountId)
                .map(ownerId -> ownerId.equals(principal.customerId()))
                .orElse(false);
    }
}
