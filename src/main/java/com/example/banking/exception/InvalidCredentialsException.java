package com.example.banking.exception;

/**
 * Login failed.
 *
 * Carries no detail about WHY, and there is deliberately only one of these rather than
 * separate unknown-user / wrong-password / disabled-account exceptions. Distinguishing
 * them would turn the login endpoint into a user enumeration oracle: an attacker could
 * confirm which email addresses bank here before attempting a single password, which is
 * useful for credential stuffing and for targeted phishing regardless of whether any
 * password is ever guessed.
 */
public class InvalidCredentialsException extends BankingException {

    public InvalidCredentialsException() {
        super("Invalid email or password");
    }

    @Override
    public String getProblemType() {
        return "invalid-credentials";
    }
}
