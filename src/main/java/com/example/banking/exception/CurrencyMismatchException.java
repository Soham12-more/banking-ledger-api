package com.example.banking.exception;

public class CurrencyMismatchException extends BankingException {

    public CurrencyMismatchException(String sourceCurrency, String destinationCurrency) {
        super("Cannot move money between %s and %s accounts; no FX in this system"
                .formatted(sourceCurrency, destinationCurrency));
    }

    @Override
    public String getProblemType() {
        return "currency-mismatch";
    }
}
