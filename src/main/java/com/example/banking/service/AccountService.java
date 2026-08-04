package com.example.banking.service;

import com.example.banking.domain.*;
import com.example.banking.exception.AccountNotFoundException;
import com.example.banking.repo.AccountRepository;
import com.example.banking.repo.CustomerRepository;
import com.example.banking.repo.LedgerEntryRepository;
import com.example.banking.repo.ReconciliationBreak;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Account and customer lifecycle, plus the read side. No money moves here -- that is
 * {@link TransferExecutor}'s job exclusively.
 */
@Service
public class AccountService {

    private final AccountRepository accounts;
    private final CustomerRepository customers;
    private final LedgerEntryRepository ledger;

    public AccountService(AccountRepository accounts, CustomerRepository customers,
                          LedgerEntryRepository ledger) {
        this.accounts = accounts;
        this.customers = customers;
        this.ledger = ledger;
    }

    @Transactional
    public Customer createCustomer(String fullName, String email, String passwordHash, Role role) {
        return customers.save(new Customer(fullName, email, passwordHash, role));
    }

    /**
     * Opens an account at a zero balance, always.
     *
     * There is deliberately no "opening balance" parameter. Money may only enter an
     * account through a ledger-posting movement -- a deposit -- because an account
     * seeded with a balance directly would be unpaired money: its balance would not
     * equal the sum of its ledger entries, and {@link #reconcile()} would report it as
     * a break on day one. Keeping this door shut is what lets reconciliation be a
     * meaningful assertion rather than a formality.
     */
    @Transactional
    public Account openAccount(Long customerId, String currency) {
        Account account = new Account(generateAccountNumber(), customerId,
                AccountKind.CUSTOMER, currency, BigDecimal.ZERO);
        return accounts.save(account);
    }

    @Transactional(readOnly = true)
    public Account getAccount(Long accountId) {
        return accounts.findById(accountId)
                .orElseThrow(() -> new AccountNotFoundException(accountId));
    }

    /** GET /api/v1/accounts/{id}/balance -- one indexed row read, not an aggregate. */
    @Transactional(readOnly = true)
    public BigDecimal getBalance(Long accountId) {
        return getAccount(accountId).getBalance();
    }

    /** GET /api/v1/accounts/{id}/statement -- newest entry first. */
    @Transactional(readOnly = true)
    public Page<LedgerEntry> getStatement(Long accountId, Pageable pageable) {
        if (!accounts.existsById(accountId)) {
            throw new AccountNotFoundException(accountId);
        }
        return ledger.findByAccountIdOrderByIdDesc(accountId, pageable);
    }

    /**
     * Proves materialised balance == SUM(ledger) for every account. Empty means healthy.
     * Exposed as a service method so an operator endpoint or a scheduled audit can call
     * it; the tests assert on it after every concurrent run.
     */
    @Transactional(readOnly = true)
    public List<ReconciliationBreak> reconcile() {
        return accounts.findReconciliationBreaks();
    }

    /**
     * Random rather than max(account_number)+1.
     *
     * The old JDBC version derived the next number from the current maximum, which is a
     * read-then-write race: two concurrent openings read the same maximum and generate
     * the same number, and only the UNIQUE constraint stops one of them. Random with a
     * retry on collision has no such window. A production system would use a dedicated
     * Postgres sequence.
     */
    private String generateAccountNumber() {
        for (int attempt = 0; attempt < 10; attempt++) {
            String candidate = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_00L, 9_999_999_99L));
            if (accounts.findByAccountNumber(candidate).isEmpty()) {
                return candidate;
            }
        }
        throw new IllegalStateException("Could not allocate a free account number after 10 attempts");
    }
}
