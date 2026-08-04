package com.example.banking.exception;

public class SameAccountTransferException extends BankingException {

    public SameAccountTransferException(Long accountId) {
        super("Source and destination are both account " + accountId);
    }

    @Override
    public String getProblemType() {
        return "same-account-transfer";
    }
}
