-- ---------------------------------------------------------------------------
-- Idempotency keys become per-caller, and movements record who initiated them.
--
-- One column serves both purposes, because they are the same fact: the principal that
-- initiated a movement is also the scope its idempotency key lives in.
--
-- WHY SCOPING MATTERS
--
-- A globally unique idempotency_key means the key namespace is shared by every customer
-- in the bank. Clients choose their own keys, and plenty choose predictable ones --
-- "transfer-1", an invoice number, a per-client counter. Under a global constraint the
-- first caller to use "transfer-1" owns it forever, and every other customer's attempt
-- to use that string collides with a movement that is not theirs. At best that is a
-- denial of service on a guessable key; at worst it is an information leak, since the
-- collision reveals that someone else's movement exists and its parameters differ
-- (the request_hash check would answer 422 for a request the caller never made).
--
-- Scoping the key to the initiating principal removes the shared namespace entirely.
-- Two customers using "transfer-1" on the same day are simply two different claims.
--
-- WHERE customer_id COMES FROM
--
-- The authenticated principal, and nowhere else. Never a request body field, never a
-- header. If the caller supplied it, they could stake claims inside another customer's
-- key scope -- squatting on keys that customer is about to use, or reading back their
-- movements by guessing key strings -- which is strictly worse than the global namespace
-- this replaces. TransferController reads it from @AuthenticationPrincipal.
--
-- WHY "NULLS NOT DISTINCT"
--
-- The column is nullable: NULL means system-initiated, a movement with no human actor
-- (test fixtures today, scheduled postings like interest accrual later). Postgres treats
-- NULLs as distinct in a unique index by default, so a plain UNIQUE (customer_id, key)
-- would enforce NOTHING for those rows -- every system-initiated claim would look unique
-- and idempotency would silently stop working exactly where nobody is watching. NULLS
-- NOT DISTINCT (Postgres 15+) makes NULL compare equal to NULL, so the system scope
-- behaves like any other scope.
-- ---------------------------------------------------------------------------

ALTER TABLE transfer_request
    ADD COLUMN initiated_by_customer_id BIGINT REFERENCES customer (id);

COMMENT ON COLUMN transfer_request.initiated_by_customer_id IS
    'Principal that initiated this movement, from the authenticated token; NULL means '
    'system-initiated. Doubles as the idempotency key scope. Never client-supplied.';

-- The global namespace goes away. Auto-generated name from the column-level UNIQUE in V1.
ALTER TABLE transfer_request
    DROP CONSTRAINT transfer_request_idempotency_key_key;

ALTER TABLE transfer_request
    ADD CONSTRAINT transfer_request_key_per_caller
        UNIQUE NULLS NOT DISTINCT (initiated_by_customer_id, idempotency_key);

-- Audit access path: "show me every movement this teller initiated".
CREATE INDEX idx_transfer_initiated_by ON transfer_request (initiated_by_customer_id, created_at DESC);
