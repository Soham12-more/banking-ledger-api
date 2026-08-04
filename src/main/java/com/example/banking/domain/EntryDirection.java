package com.example.banking.domain;

import java.math.BigDecimal;

/**
 * Sign convention: CREDIT increases the account balance, DEBIT decreases it.
 * Every movement writes exactly one of each, of equal amount, so the ledger sums to
 * zero across all accounts at all times.
 */
public enum EntryDirection {
    DEBIT {
        @Override
        public BigDecimal applyTo(BigDecimal balance, BigDecimal amount) {
            return balance.subtract(amount);
        }
    },
    CREDIT {
        @Override
        public BigDecimal applyTo(BigDecimal balance, BigDecimal amount) {
            return balance.add(amount);
        }
    };

    public abstract BigDecimal applyTo(BigDecimal balance, BigDecimal amount);
}
