package com.example.banking.exception;

public class AccountNotFoundException extends BankingException {

    private final Long accountId;

    public AccountNotFoundException(Long accountId) {
        super("No account with id " + accountId);
        this.accountId = accountId;
    }

    @Override
    public String getProblemType() {
        return "account-not-found";
    }

    public Long getAccountId() {
        return accountId;
    }
}
