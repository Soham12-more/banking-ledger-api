package com.example.banking.domain;

public enum Role {
    CUSTOMER,
    TELLER,
    /** The bank itself. Owns SYSTEM accounts; never authenticates. */
    SYSTEM
}
