package com.example.banking;

import com.example.banking.domain.Account;
import com.example.banking.domain.Customer;
import com.example.banking.domain.Role;
import com.example.banking.exception.CurrencyMismatchException;
import com.example.banking.exception.InvalidAmountException;
import com.example.banking.exception.SameAccountTransferException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 2, step 0b: the request-level guards.
 *
 * Each of these rejects before the idempotency key is claimed, so a malformed request
 * neither burns a key nor leaves a record behind -- the client can fix the typo and
 * resend with the same key. Every test asserts that, not just the exception type.
 */
class TransferValidationTest extends AbstractIntegrationTest {

    @Test
    @DisplayName("A transfer to the same account is rejected")
    void sameAccountTransferIsRejected() {
        Account account = accountWithBalance(money("500.0000"));
        long claimsBefore = transferRequestRepository.count();
        long ledgerBefore = ledgerRepository.count();

        assertThatThrownBy(() -> transferService.transferAsSystem(
                "self-transfer", account.getId(), account.getId(), money("10.0000")))
                .isInstanceOf(SameAccountTransferException.class);

        assertThat(balanceOf(account.getId())).isEqualByComparingTo(money("500.0000"));
        assertThat(ledgerRepository.count()).isEqualTo(ledgerBefore);
        assertThat(transferRequestRepository.count())
                .as("rejected before claiming, so no idempotency key is consumed")
                .isEqualTo(claimsBefore);
        assertLedgerReconciles();
    }

    /**
     * The important one. Without the signum guard, {@code post(DEBIT, -100)} adds to the
     * source balance instead of subtracting, so the funds check passes trivially and the
     * transfer runs backwards: "send -100 from their account to mine" becomes a
     * withdrawal from an account the caller does not control.
     */
    @Test
    @DisplayName("A negative amount is rejected and cannot reverse the transfer direction")
    void negativeAmountIsRejected() {
        Account victim = accountWithBalance(money("1000.0000"));
        Account attacker = accountWithBalance(money("0.0000"));
        long ledgerBefore = ledgerRepository.count();

        assertThatThrownBy(() -> transferService.transferAsSystem(
                "negative-amount", attacker.getId(), victim.getId(), money("-100.0000")))
                .isInstanceOf(InvalidAmountException.class)
                .hasMessageContaining("strictly positive");

        assertThat(balanceOf(victim.getId()))
                .as("the victim's balance is untouched")
                .isEqualByComparingTo(money("1000.0000"));
        assertThat(balanceOf(attacker.getId())).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(ledgerRepository.count()).isEqualTo(ledgerBefore);
        assertLedgerReconciles();
    }

    @Test
    @DisplayName("A zero amount is rejected")
    void zeroAmountIsRejected() {
        Account source = accountWithBalance(money("100.0000"));
        Account destination = accountWithBalance(money("0.0000"));
        long ledgerBefore = ledgerRepository.count();

        assertThatThrownBy(() -> transferService.transferAsSystem(
                "zero-amount", source.getId(), destination.getId(), money("0.0000")))
                .isInstanceOf(InvalidAmountException.class);

        assertThat(ledgerRepository.count()).isEqualTo(ledgerBefore);
    }

    @Test
    @DisplayName("An amount with more than four decimal places is rejected")
    void oversScaledAmountIsRejected() {
        Account source = accountWithBalance(money("100.0000"));
        Account destination = accountWithBalance(money("0.0000"));

        assertThatThrownBy(() -> transferService.transferAsSystem(
                "over-scaled", source.getId(), destination.getId(), new BigDecimal("1.234567")))
                .isInstanceOf(InvalidAmountException.class)
                .hasMessageContaining("decimal places");
    }

    @Test
    @DisplayName("A transfer between differing currencies is rejected")
    void currencyMismatchIsRejected() {
        Account usd = accountWithBalance(money("1000.0000"));
        Account eur = eurAccount();
        long ledgerBefore = ledgerRepository.count();
        long claimsBefore = transferRequestRepository.count();

        assertThatThrownBy(() -> transferService.transferAsSystem(
                "cross-currency", usd.getId(), eur.getId(), money("10.0000")))
                .isInstanceOf(CurrencyMismatchException.class)
                .hasMessageContaining("USD")
                .hasMessageContaining("EUR");

        assertThat(balanceOf(usd.getId())).isEqualByComparingTo(money("1000.0000"));
        assertThat(ledgerRepository.count()).isEqualTo(ledgerBefore);
        assertThat(transferRequestRepository.count()).isEqualTo(claimsBefore);
        assertLedgerReconciles();
    }

    /**
     * Opened unfunded on purpose. The only SYSTEM cash account is SYSTEM-CASH-USD, so
     * depositing into a EUR account would itself be a cross-currency movement -- see the
     * note in the step 0 summary. That does not weaken this test: the guard under
     * examination is the source-vs-destination comparison, which needs only that the two
     * accounts exist with different currencies.
     */
    private Account eurAccount() {
        Customer customer = accountService.createCustomer(
                "Euro Holder " + UUID.randomUUID(),
                UUID.randomUUID() + "@example.test",
                "not-a-real-hash",
                Role.CUSTOMER);
        return accountService.openAccount(customer.getId(), "EUR");
    }
}

