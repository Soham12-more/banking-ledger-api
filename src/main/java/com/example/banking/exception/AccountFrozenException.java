package com.example.banking.exception;

import com.example.banking.domain.AccountStatus;

public class AccountFrozenException extends BankingException {

    private final Long accountId;
    private final AccountStatus status;

    public AccountFrozenException(Long accountId, AccountStatus status) {
        super("Account %d is %s and cannot take part in a money movement"
                .formatted(accountId, status));
        this.accountId = accountId;
        this.status = status;
    }

    @Override
    public String getProblemType() {
        return "account-frozen";
    }

    public Long getAccountId() {
        return accountId;
    }

    public AccountStatus getStatus() {
        return status;
    }
}
