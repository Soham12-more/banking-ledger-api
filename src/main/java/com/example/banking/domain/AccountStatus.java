package com.example.banking.domain;

public enum AccountStatus {
    ACTIVE,
    /** Can be read, but rejects any movement in either direction. */
    FROZEN,
    CLOSED
}
