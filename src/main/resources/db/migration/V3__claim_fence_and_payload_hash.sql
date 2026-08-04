-- ---------------------------------------------------------------------------
-- Closes the takeover hole introduced with the CLAIMED state in V2.
--
-- V2 let an abandoned claim be taken over on a pure time check. That is unsafe on its
-- own, because "the claim is old" is not the same as "the original process is dead". A
-- process can be slow -- a long GC pause, a stalled socket, a lock wait -- cross the
-- timeout, have its claim taken over and executed by someone else, and then wake up and
-- commit its own transfer. The result is the exact double-spend the idempotency key
-- exists to prevent, and it is invisible: two COMPLETED movements, both internally
-- consistent, both reconciling.
--
-- Two mechanisms replace the clock as the arbiter.
--
-- 1. claim_generation -- a fence token.
--
--    Every takeover increments it. The executor's completion update is conditional on
--    the generation it was handed when it acquired the claim, so a revived slow process
--    matches zero rows, throws, and rolls back its ledger writes instead of committing
--    them. The revived process cannot know it was superseded by looking at a clock; it
--    finds out by trying to commit and being refused. This is the standard fencing-token
--    answer to "a lease expired but the leaseholder does not know it yet".
--
--    Ordering works out in every interleaving because the conditional UPDATE takes a row
--    lock on transfer_request:
--      - takeover commits first  -> the original's completion sees a bumped generation,
--                                   matches 0 rows, rolls back;
--      - completion commits first -> the takeover's UPDATE requires status = 'CLAIMED',
--                                   sees COMPLETED, matches 0 rows, and the caller falls
--                                   through to the ordinary replay path;
--      - concurrent               -> the second blocks on the row lock until the first
--                                   commits, then reduces to one of the two above.
--
-- 2. Takeover additionally requires that no ledger entries exist for the request.
--
--    Because the CLAIMED -> COMPLETED flip happens in the same transaction as the ledger
--    writes, "CLAIMED with ledger rows" is unreachable in normal operation. Checking it
--    anyway costs one NOT EXISTS and means that if that invariant is ever broken -- by a
--    future refactor that splits the transaction, or by hand-editing -- takeover refuses
--    rather than moving money a second time on top of money that already moved. The
--    database evaluates the condition inside the UPDATE, so it cannot be raced.
--
-- request_hash makes the "same request?" test general rather than field-by-field, and
-- applies it on EVERY replay rather than only on the FAILED-retry path.
-- ---------------------------------------------------------------------------

-- Fence token. Starts at 0; each successful takeover bumps it by exactly 1, so a caller
-- that matched on generation N knows its new generation is N+1 without reading back.
ALTER TABLE transfer_request
    ADD COLUMN claim_generation BIGINT NOT NULL DEFAULT 0;

-- SHA-256 (hex) over the canonical request payload. See RequestFingerprint.
ALTER TABLE transfer_request
    ADD COLUMN request_hash TEXT;

-- No rows exist in a fresh database. A real deployment would backfill from the existing
-- columns here; the placeholder keeps the NOT NULL below honest either way, and will not
-- match any freshly computed hash, so legacy rows fail closed with 422 rather than
-- silently accepting a mismatched replay.
UPDATE transfer_request SET request_hash = 'legacy-unhashed' WHERE request_hash IS NULL;

ALTER TABLE transfer_request
    ALTER COLUMN request_hash SET NOT NULL;

ALTER TABLE transfer_request
    ADD CONSTRAINT transfer_claim_generation_non_negative CHECK (claim_generation >= 0);
