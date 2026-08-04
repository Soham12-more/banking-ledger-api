package com.example.banking.exception;

import java.math.BigDecimal;

public class InvalidAmountException extends BankingException {

    public InvalidAmountException(BigDecimal amount, String reason) {
        super("Amount %s is not valid: %s".formatted(amount, reason));
    }

    @Override
    public String getProblemType() {
        return "invalid-amount";
    }
}
