package com.example.banking.domain;

public enum AccountKind {
    /** Held by a real customer. May never go negative. */
    CUSTOMER,
    /** The bank's own cash / suspense side of deposits and withdrawals. May go negative. */
    SYSTEM
}
