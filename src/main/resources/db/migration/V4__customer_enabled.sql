-- ---------------------------------------------------------------------------
-- Authentication support: customers can be disabled.
--
-- A JWT is a bearer token: once issued it is valid until it expires, and nothing about
-- the token itself changes when the account behind it is closed, suspended or deleted.
-- Verifying only the signature and the expiry would therefore leave a window -- as long
-- as the token lifetime -- in which a revoked user keeps full access.
--
-- The JWT filter closes that window by re-resolving the subject on every request and
-- rejecting tokens whose customer is missing or disabled. This column is what "disabled"
-- reads from. It is the reason the filter does a database lookup per request rather than
-- trusting the token's claims, which is the usual and usually wrong shortcut.
-- ---------------------------------------------------------------------------

ALTER TABLE customer
    ADD COLUMN enabled BOOLEAN NOT NULL DEFAULT TRUE;

-- The SYSTEM pseudo-customer owns the bank's cash account and must never authenticate.
-- Disabling it means that even if a token were somehow minted for it, the filter would
-- reject it on the same code path as any other revoked user.
UPDATE customer SET enabled = FALSE WHERE role = 'SYSTEM';
