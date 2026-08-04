package com.example.banking.exception;

import java.math.BigDecimal;

public class InsufficientFundsException extends BankingException {

    private final Long accountId;
    private final BigDecimal available;
    private final BigDecimal requested;

    public InsufficientFundsException(Long accountId, BigDecimal available, BigDecimal requested) {
        super("Account %d has %s available but %s was requested"
                .formatted(accountId, available, requested));
        this.accountId = accountId;
        this.available = available;
        this.requested = requested;
    }

    @Override
    public String getProblemType() {
        return "insufficient-funds";
    }

    public Long getAccountId() {
        return accountId;
    }

    public BigDecimal getAvailable() {
        return available;
    }

    public BigDecimal getRequested() {
        return requested;
    }
}
