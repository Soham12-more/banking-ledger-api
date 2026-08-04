-- ---------------------------------------------------------------------------
-- Phase 1 baseline schema: double-entry ledger.
--
-- Design notes that the entity classes depend on:
--   * Money is NUMERIC(19,4) everywhere. Postgres NUMERIC is exact decimal, so it
--     maps losslessly to java.math.BigDecimal. There is no double/float anywhere.
--   * Account.balance is a MATERIALISED balance. It is a cache of the ledger, not
--     the source of truth. It is only ever written inside the same transaction that
--     writes the paired ledger rows, so the two can never drift. See the
--     reconciliation query at the bottom of this file.
--   * Every money movement -- transfer, deposit, withdrawal -- is modelled the same
--     way: one transfer_request parent plus exactly two ledger_entry children
--     (one DEBIT, one CREDIT) of equal amount. Deposits and withdrawals get their
--     counterparty from a SYSTEM account so that SUM(debits) = SUM(credits) holds
--     globally, with no special cases.
-- ---------------------------------------------------------------------------

CREATE TABLE customer (
    id             BIGSERIAL    PRIMARY KEY,
    external_id    UUID         NOT NULL UNIQUE,
    full_name      TEXT         NOT NULL,
    email          TEXT         NOT NULL UNIQUE,
    password_hash  TEXT         NOT NULL,
    role           TEXT         NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT customer_role_valid CHECK (role IN ('CUSTOMER', 'TELLER', 'SYSTEM'))
);

CREATE TABLE account (
    id              BIGSERIAL      PRIMARY KEY,
    account_number  TEXT           NOT NULL UNIQUE,
    customer_id     BIGINT         NOT NULL REFERENCES customer (id),
    kind            TEXT           NOT NULL DEFAULT 'CUSTOMER',
    currency        CHAR(3)        NOT NULL,
    balance         NUMERIC(19, 4) NOT NULL DEFAULT 0,
    status          TEXT           NOT NULL DEFAULT 'ACTIVE',
    created_at      TIMESTAMPTZ    NOT NULL DEFAULT now(),

    CONSTRAINT account_kind_valid   CHECK (kind IN ('CUSTOMER', 'SYSTEM')),
    CONSTRAINT account_status_valid CHECK (status IN ('ACTIVE', 'FROZEN', 'CLOSED')),

    -- Last line of defence behind the service-level funds check. If a bug ever let a
    -- customer balance go negative, the transaction dies at COMMIT rather than
    -- silently persisting an overdraft. SYSTEM accounts are the bank's own cash /
    -- suspense side of a deposit and are expected to run negative, so they opt out.
    CONSTRAINT account_balance_non_negative CHECK (kind = 'SYSTEM' OR balance >= 0)
);

CREATE INDEX idx_account_customer ON account (customer_id);

CREATE TABLE transfer_request (
    id                     BIGSERIAL      PRIMARY KEY,

    -- The idempotency contract. A replayed Idempotency-Key must return the original
    -- result instead of moving money a second time. The UNIQUE index is what actually
    -- enforces that under concurrency: two racing replays both try to INSERT, exactly
    -- one wins, and the loser gets a constraint violation it can turn into a read of
    -- the winner's row. An application-level "SELECT then INSERT" check alone would
    -- not be safe -- both threads could pass the SELECT before either INSERTs.
    idempotency_key        TEXT           NOT NULL UNIQUE,

    kind                   TEXT           NOT NULL,
    source_account_id      BIGINT         NOT NULL REFERENCES account (id),
    destination_account_id BIGINT         NOT NULL REFERENCES account (id),
    amount                 NUMERIC(19, 4) NOT NULL,
    currency               CHAR(3)        NOT NULL,
    status                 TEXT           NOT NULL,
    created_at             TIMESTAMPTZ    NOT NULL DEFAULT now(),
    completed_at           TIMESTAMPTZ,

    CONSTRAINT transfer_kind_valid     CHECK (kind IN ('TRANSFER', 'DEPOSIT', 'WITHDRAWAL')),
    CONSTRAINT transfer_status_valid   CHECK (status IN ('COMPLETED', 'FAILED')),
    CONSTRAINT transfer_amount_positive CHECK (amount > 0),
    CONSTRAINT transfer_distinct_sides  CHECK (source_account_id <> destination_account_id)
);

CREATE TABLE ledger_entry (
    id            BIGSERIAL      PRIMARY KEY,
    transfer_id   BIGINT         NOT NULL REFERENCES transfer_request (id),
    account_id    BIGINT         NOT NULL REFERENCES account (id),
    direction     TEXT           NOT NULL,
    amount        NUMERIC(19, 4) NOT NULL,

    -- Balance of account_id immediately after this entry was posted. Captured under
    -- the row lock, so it is a true point-in-time value, not a later re-read.
    balance_after NUMERIC(19, 4) NOT NULL,
    created_at    TIMESTAMPTZ    NOT NULL DEFAULT now(),

    CONSTRAINT ledger_direction_valid  CHECK (direction IN ('DEBIT', 'CREDIT')),
    CONSTRAINT ledger_amount_positive  CHECK (amount > 0),

    -- A movement posts at most one entry per (account, direction). Makes a
    -- double-post structurally impossible rather than merely unlikely.
    CONSTRAINT ledger_entry_unique_side UNIQUE (transfer_id, account_id, direction)
);

-- Statement pagination and the reconciliation aggregate both drive off account_id.
CREATE INDEX idx_ledger_account_created ON ledger_entry (account_id, id DESC);
CREATE INDEX idx_ledger_transfer        ON ledger_entry (transfer_id);

-- ---------------------------------------------------------------------------
-- The bank's own counterparty. A customer deposit is really a transfer from the
-- bank's cash account into the customer's account; a withdrawal is the reverse.
-- Giving those movements a real counterparty row is what keeps double entry honest.
-- ---------------------------------------------------------------------------
INSERT INTO customer (external_id, full_name, email, password_hash, role)
VALUES ('00000000-0000-0000-0000-000000000001', 'System', 'system@bank.internal', 'x', 'SYSTEM');

INSERT INTO account (account_number, customer_id, kind, currency, balance, status)
SELECT 'SYSTEM-CASH-USD', c.id, 'SYSTEM', 'USD', 0, 'ACTIVE'
FROM customer c
WHERE c.email = 'system@bank.internal';

-- ---------------------------------------------------------------------------
-- RECONCILIATION
--
-- Proves materialised balance == SUM(ledger) for every account. Must return zero
-- rows. Exposed as AccountRepository.findReconciliationBreaks() and asserted by the
-- concurrency tests.
--
--   SELECT a.id,
--          a.account_number,
--          a.balance AS materialised,
--          COALESCE(SUM(CASE WHEN l.direction = 'CREDIT' THEN l.amount
--                            ELSE -l.amount END), 0) AS ledger_sum
--   FROM account a
--   LEFT JOIN ledger_entry l ON l.account_id = a.id
--   GROUP BY a.id, a.account_number, a.balance
--   HAVING a.balance <> COALESCE(SUM(CASE WHEN l.direction = 'CREDIT' THEN l.amount
--                                         ELSE -l.amount END), 0);
--
-- A second, stronger invariant -- that the ledger itself is internally balanced --
-- is that total credits equal total debits across the whole table:
--
--   SELECT SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE -amount END)
--   FROM ledger_entry;   -- must be exactly 0
-- ---------------------------------------------------------------------------
