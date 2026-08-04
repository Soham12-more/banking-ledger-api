-- ---------------------------------------------------------------------------
-- Idempotency records gain a lifecycle: CLAIMED -> COMPLETED | FAILED.
--
-- Phase 1 inserted the transfer_request row inside the same transaction that moved the
-- money, so the row only ever existed in one state: committed and COMPLETED. That was
-- simple but it left a real hole. The claim and the execution were indistinguishable, so
-- a process that died after claiming (or one still in flight) was invisible to a replay:
-- the replay found a row with no ledger entries and no way to tell "still working" from
-- "crashed" from "finished".
--
-- The claim is now committed separately and up front, which makes the in-flight state
-- observable and gives a replay something definite to answer with:
--
--   CLAIMED   -- a request with this key is in flight. Replays are rejected with 409
--                rather than being allowed to double-spend or to see a raw duplicate-key
--                error. A claim older than the configured timeout is treated as
--                abandoned and may be taken over, so a crashed process cannot wedge a
--                key permanently.
--   COMPLETED -- money moved. Replays get the original result.
--   FAILED    -- the movement was attempted and rejected (insufficient funds, frozen
--                account). The ledger is untouched, so a fresh attempt on the same key
--                is legitimate and allowed.
--
-- Trade-off worth naming: because the claim commits before the money moves, a failed
-- transfer now leaves a FAILED row behind where Phase 1 left nothing at all. The
-- all-or-nothing guarantee on MONEY is unchanged -- balances and ledger entries still
-- commit or roll back together in a single transaction. Only the bookkeeping outlives
-- the failure, which is the entire point.
-- ---------------------------------------------------------------------------

ALTER TABLE transfer_request DROP CONSTRAINT transfer_status_valid;

ALTER TABLE transfer_request
    ADD CONSTRAINT transfer_status_valid CHECK (status IN ('CLAIMED', 'COMPLETED', 'FAILED'));

-- When the current claim was staked. Distinct from created_at, which records when the
-- key was first seen: taking over an abandoned or failed claim refreshes claimed_at but
-- must not rewrite the row's original history.
ALTER TABLE transfer_request
    ADD COLUMN claimed_at TIMESTAMPTZ NOT NULL DEFAULT now();

-- Problem-type slug of whatever rejected the movement, e.g. 'insufficient-funds'.
-- Diagnostic only; never returned to a caller as-is.
ALTER TABLE transfer_request
    ADD COLUMN failure_code TEXT;

-- Supports sweeping for abandoned claims.
CREATE INDEX idx_transfer_status_claimed_at ON transfer_request (status, claimed_at);

-- A COMPLETED movement must have a completion timestamp; a CLAIMED one must not.
ALTER TABLE transfer_request
    ADD CONSTRAINT transfer_completed_at_consistent
        CHECK ((status = 'COMPLETED' AND completed_at IS NOT NULL)
            OR (status <> 'COMPLETED' AND completed_at IS NULL));
