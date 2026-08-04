package com.example.banking.repo;

import java.math.BigDecimal;

/**
 * Projection for {@link AccountRepository#findReconciliationBreaks()}. Each instance is
 * an account whose materialised balance has drifted from its ledger -- which, given the
 * transactional invariant, should be impossible.
 */
public interface ReconciliationBreak {

    Long getAccountId();

    String getAccountNumber();

    BigDecimal getMaterialisedBalance();

    BigDecimal getLedgerBalance();
}
