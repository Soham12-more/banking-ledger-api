# banking-api

A REST banking API built on a double-entry ledger. Every movement of money — transfer, deposit, withdrawal — writes a matched pair of debit and credit rows inside a single transaction, and the materialised account balance is updated in that same transaction so the two can never disagree. The project exists to demonstrate correct concurrent money handling rather than feature breadth: pessimistic row locking with a deadlock-free acquisition order, an idempotency mechanism that survives crashes and slow processes without double-spending, and a test suite that runs against a real PostgreSQL instance because most of the behaviour under test does not exist on an in-memory database.

Java 21 · Spring Boot 3.5 · PostgreSQL 16 · Flyway · Spring Security 6 + JWT · Testcontainers

**Live demo:** https://banking-ledger-api-cs7w.onrender.com — deployed on Render's free plan, so the first request after a quiet period can take about 50 seconds while the instance wakes up. Every endpoint except `POST /api/v1/auth/login` needs a JWT, so an unauthenticated call such as `GET /api/v1/accounts/1` answers `401` with a problem+json body. There is no public demo account.

---

## Run it

### Prerequisites

**JDK 21, registered as a Maven toolchain.** The build hard-fails without it:

```
[ERROR] No toolchain found for type jdk
[ERROR] jdk [ vendor='temurin' version='21' ]
```

That failure is deliberate. Setting `maven.compiler.release=21` alone constrains the source level but still runs the compiler and the Surefire fork on whatever JDK is on `PATH`, so bytecode is verified by a different VM than production uses and tests exercise a different runtime's Hibernate/ByteBuddy behaviour. The toolchain makes source level and runtime agree, and refusing to fall back silently is what keeps that true.

```bash
cp toolchains.xml.example ~/.m2/toolchains.xml
# then edit <jdkHome> to point at your JDK 21
```

Grab a JDK 21 from [Adoptium](https://adoptium.net/temurin/releases/?version=21) — the `.zip`/`.tar.gz` needs no installer and no admin rights.

**Docker**, running. The tests start a real PostgreSQL 16 container via Testcontainers. No Docker means no test run.

**Maven is not required** — the wrapper is committed, so `./mvnw` bootstraps it on a fresh clone.

### Environment

```bash
cp .env.example .env
```

| Variable | Required | Notes |
|---|---|---|
| `JWT_SECRET` | **yes** | HMAC-SHA256 signing key, ≥ 32 bytes. No default anywhere — the application refuses to start without it. Generate with `openssl rand -base64 48`. |
| `DB_URL` | no | Defaults to `jdbc:postgresql://localhost:5432/banking`. |
| `DB_USER` | no | Defaults to `banking`. |
| `DB_PASSWORD` | no | Defaults to `banking`. A local placeholder, not a credential to anything reachable — override it anywhere real. |

`JWT_SECRET` has no fallback on purpose. A default would ship inside the jar and become the key that every unconfigured deployment silently signs with; a loud boot failure is strictly better than a quiet compromise. `JwtProperties` also overrides `toString()` to redact, because a record's generated `toString` plus one `log.info("{}", props)` puts the signing key in a log file.

### Commands

```bash
./mvnw test          # full suite; starts a Postgres container
./mvnw spring-boot:run
./mvnw -q -DskipTests package
```

Flyway owns the schema. `spring.jpa.hibernate.ddl-auto` is pinned to `validate`, so Hibernate checks its mappings against the migrated tables at boot and fails fast on a mismatch, but can never alter anything itself.

---

## Design: why a ledger, not a balance column

The obvious design is a `balance` column that transfers add to and subtract from. It is smaller, faster to read, and wrong in a way that only shows up when it matters.

A mutable balance keeps no history. When a balance is wrong there is nothing to reconstruct it from and no way to tell whether it was wrong from a bug, a partial failure, or a double-applied retry — the evidence was overwritten by the thing that destroyed it. Auditability is not an add-on you bolt onto that later; it has to be the storage model.

So the ledger is the source of truth. `ledger_entry` is append-only: no setters, no update path anywhere in the application, and corrections are made by posting a compensating movement rather than editing history. Every movement writes exactly two rows, one `DEBIT` and one `CREDIT` of equal amount, and a `UNIQUE (transfer_id, account_id, direction)` constraint makes a double-post structurally impossible instead of merely unlikely.

Deposits and withdrawals are modelled as transfers against a seeded `SYSTEM-CASH-USD` account rather than as one-sided postings. That is what makes double entry unconditional — **no code path anywhere writes a single ledger row** — and it means reconciliation needs no special cases.

`account.balance` still exists, as a materialised cache, so reading a balance is one indexed row fetch instead of an aggregate over every entry the account has ever had. The invariant that makes it safe: it is only ever mutated inside the same transaction, and under the same row lock, that writes the paired ledger rows. Balance and ledger commit or roll back together.

Money is `NUMERIC(19,4)` in Postgres and `BigDecimal` in Java, end to end. No `double`, no `float`.

### The reconciliation query

The materialised balance is a claim. This proves it:

```sql
SELECT a.id,
       a.account_number,
       a.balance AS materialised,
       COALESCE(SUM(CASE WHEN l.direction = 'CREDIT' THEN l.amount
                         ELSE -l.amount END), 0) AS ledger_sum
FROM account a
LEFT JOIN ledger_entry l ON l.account_id = a.id
GROUP BY a.id, a.account_number, a.balance
HAVING a.balance <> COALESCE(SUM(CASE WHEN l.direction = 'CREDIT' THEN l.amount
                                      ELSE -l.amount END), 0);
```

**It must return zero rows.** It is exposed as `AccountRepository.findReconciliationBreaks()` and asserted after every concurrent test run.

A second, stronger invariant is that the ledger is internally balanced — total credits and debits cancel exactly, because every movement writes one of each at the same amount:

```sql
SELECT SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE -amount END)
FROM ledger_entry;   -- must be exactly 0
```

For this to mean anything, money must never enter an account except through a ledger-posting movement. `AccountService.openAccount` therefore takes **no** opening balance parameter — an account seeded with a balance directly would be unpaired money and would show up as a break on day one, and reconciliation would degrade into a formality.

---

## Concurrency

### Pessimistic locking, and why not optimistic

Both accounts in a transfer are loaded with `@Lock(PESSIMISTIC_WRITE)`, which Hibernate renders as `SELECT ... FOR UPDATE`. A concurrent transaction touching the same account blocks at that `SELECT` until the first commits or rolls back, so the read-check-write sequence — read balance, verify funds, write new balance — is atomic with respect to every other transfer.

Optimistic locking via an `@Version` column would also be *safe*, in that it prevents lost updates. It is still the wrong tool here:

- **Contention is the normal case, not the exception.** Optimistic locking pays off when conflicts are rare, because the happy path costs nothing. This workload is the opposite: the concurrency test fires 50 transfers at the *same two rows*, so essentially every transaction conflicts and nearly all of them would abort.
- **Retrying does not fix it, it relocates it.** Retrying a hot-row conflict at high concurrency degrades into livelock — work repeatedly done and thrown away, throughput collapsing, worst-case latency unbounded because no thread is guaranteed to ever win. Pessimistic locking forms an orderly queue instead: each transfer waits once, then succeeds.
- **Rollback is expensive here.** An aborted transfer has already written ledger rows and touched the idempotency record. Discarding and redoing that costs far more than waiting a few milliseconds for a lock.
- **Retries interact badly with idempotency.** A retried transaction must reuse its key, producing repeated insert/rollback churn on the same unique index.

There is deliberately no `@Version` on `Account`. Layering optimistic locking on top of pessimistic locking is not merely redundant — a transaction that has already won a `SELECT ... FOR UPDATE` could still fail at flush time because some earlier, already-committed transaction bumped the version. The lock is the stronger guarantee; adding a weaker one on top only adds spurious failures.

### The ascending-account-id ordering rule

A transfer locks two rows, so acquisition order matters. Locking source-then-destination deadlocks two opposing transfers:

```
T1: transfer A -> B          T2: transfer B -> A
T1 locks A                   T2 locks B
T1 waits for B  ---------------\
                \---------------- T2 waits for A     (cycle -> deadlock)
```

`TransferExecutor` sorts the two account ids and locks `min(A,B)` first regardless of transfer direction. Both directions then request the rows in the same global order, so a hold-and-wait cycle cannot form — the classic resource-ordering solution. The ordering key must be stable: account id is immutable and unique, so it works; sorting on something mutable like balance would not give a consistent global order.

**This was verified by deliberately removing it.** Replacing the `min`/`max` sort with naive source-then-destination locking and re-running the opposing-transfer test:

```
2026-08-03T17:43:50.619  WARN  [pool-3-thread-4] o.h.engine.jdbc.spi.SqlExceptionHelper : SQL Error: 0, SQLState: 40P01
2026-08-03T17:43:50.619  ERROR [pool-3-thread-4] o.h.engine.jdbc.spi.SqlExceptionHelper : ERROR: deadlock detected
2026-08-03T17:43:51.610  WARN  [pool-3-thread-7] o.h.engine.jdbc.spi.SqlExceptionHelper : SQL Error: 0, SQLState: 40P01
2026-08-03T17:43:51.611  ERROR [pool-3-thread-7] o.h.engine.jdbc.spi.SqlExceptionHelper : ERROR: deadlock detected
2026-08-03T17:43:52.612  WARN  [ool-3-thread-12] o.h.engine.jdbc.spi.SqlExceptionHelper : SQL Error: 0, SQLState: 40P01
2026-08-03T17:43:52.613  ERROR [ool-3-thread-12] o.h.engine.jdbc.spi.SqlExceptionHelper : ERROR: deadlock detected
```

Note the one-second spacing: that is Postgres's `deadlock_timeout`, and it is the real cost. Nothing is corrupted — Postgres detects the cycle and kills one transaction with SQLSTATE `40P01` — but a routine pair of transfers becomes a random one-second failure. Restoring the sort makes the same test pass with zero failures in ~1.5s.

No `lock_timeout` is set. On Postgres, Hibernate can only translate a lock timeout into `NOWAIT` (there is no `FOR UPDATE WAIT n`), and `NOWAIT` would make contention fail instantly rather than queue — turning a correctness property ("all 50 transfers settle") into a flake. Callers should block and be served in turn; waits are bounded because every locked section is short and deadlock-free by construction.

---

## Idempotency

`POST /transfers` requires an `Idempotency-Key` header. A replay must return the original result rather than moving money twice.

### Keys are scoped per caller

The constraint is `UNIQUE NULLS NOT DISTINCT (initiated_by_customer_id, idempotency_key)`, not a global unique on the key.

A global key namespace is shared by every customer in the bank, and clients pick their own keys — often predictable ones like `transfer-1`, an invoice number, or a per-client counter. Under a global constraint the first caller to use a string owns it forever, and everyone else's attempt collides with a movement that is not theirs: a denial of service on a guessable key at best, and an information leak at worst.

`initiated_by_customer_id` comes from the authenticated principal and **nowhere else** — never a body field, never a header. If the caller supplied it they could stake claims inside another customer's key scope, which is strictly worse than the global namespace it replaces. The same column doubles as the audit trail: which teller moved this money.

### The claim lifecycle

```
                    ┌──────────┐
   claim committed  │ CLAIMED  │
   before the money └────┬─────┘
   moves                 │
              ┌──────────┴──────────┐
              │                     │
      money moved              rejected
              │                     │
        ┌─────▼─────┐         ┌─────▼────┐
        │ COMPLETED │         │  FAILED  │
        └───────────┘         └──────────┘
```

| Replay finds | Response |
|---|---|
| `COMPLETED` | The original result, flagged `replayed: true` |
| `CLAIMED`, fresh | **409 Conflict** — a request is in flight |
| `CLAIMED`, past timeout | Eligible for takeover (see below) |
| `FAILED` | A fresh attempt is allowed |

The claim is committed in its own transaction **before** the money moves. That is what makes the in-flight state observable at all: if the claim shared the money transaction, it would be invisible to everyone else until the money had already moved — precisely the window in which a replay needs to see that something is in progress.

The `CLAIMED -> COMPLETED` flip, by contrast, happens *inside* the money transaction, so a completed claim and the ledger entries proving it always appear together. This makes "CLAIMED with ledger rows present" unreachable, an invariant asserted on every reconciliation check.

A consequence worth stating plainly: a failed transfer now leaves a `FAILED` row behind where an earlier design left nothing. The guarantee about *money* is unchanged — zero ledger rows, zero balance movement — but the bookkeeping outlives the failure, which is the entire point. Without it, a crash is indistinguishable from a rejection.

Every replay is also checked against a SHA-256 fingerprint of the canonical request payload. A key replayed with different parameters gets **422**, not the original response: returning the stored result would answer a question the caller never asked. The amount is canonicalised to 4 decimal places before hashing, so a client that formats `100` one time and `100.00` the next still gets a replay rather than a spurious 422.

### Why a timeout alone cannot make takeover safe

If a claim is `CLAIMED` and old, the owning process might be dead — or it might just be slow. A long GC pause, a stalled socket, a long lock wait. **A clock cannot tell these apart.** Take the claim away from a process that is merely slow, execute the transfer, and then watch it wake up and commit its own copy, and you have the exact double-spend the idempotency key exists to prevent — invisible, because both movements are internally consistent and both reconcile.

Two mechanisms replace the clock as arbiter.

**1. `claim_generation`, a fence token.** Every takeover increments it. The executor may only complete a claim at the generation it was handed, via a conditional update:

```sql
UPDATE transfer_request
   SET status = 'COMPLETED', completed_at = ?
 WHERE id = ? AND claim_generation = ? AND status = 'CLAIMED'
```

A superseded process matches zero rows, throws, and **rolls back its own ledger writes**. It cannot detect its supersession by looking at a clock; it finds out by trying to commit and being refused. Because the update takes a row lock, every interleaving reduces to one of two safe outcomes: if the takeover commits first, the original's completion sees a bumped generation and rolls back; if the completion commits first, the takeover's `status = 'CLAIMED'` predicate fails and the caller falls through to the ordinary replay path.

**2. Takeover requires that no ledger entries exist for the claim**, evaluated as a `NOT EXISTS` inside the takeover `UPDATE` itself so it cannot be raced. If that state ever occurs — money moved, status never flipped — takeover refuses rather than replaying a transfer on top of money that already moved, and surfaces a conflict for a human to resolve.

With both in place, `banking.idempotency.claim-timeout` (default `PT15M`) is a backstop rather than a correctness parameter: it bounds how long a genuinely crashed process can hold a key hostage. Erring long is the cheap direction — too long merely delays recovery and callers get an explicable 409 meanwhile; too short causes takeover churn against live owners.

---

## Bugs this design caught

Three defects that shipped into the working tree and were caught before they mattered. Each is worth reading for the mechanism, not the symptom.

### a) Hibernate's first-level cache silently defeating a row lock

**Symptom.** The 50-thread conservation assertion failed: `expected 2000.0000 but was 2450.0000`. Money had been created.

**Mechanism.** `TransferExecutor` needed the source account's currency to stamp onto the idempotency record, and read it with `accounts.findById(sourceId).getCurrency()` *before* acquiring the locks. That put the `Account` into the persistence context. When the code then called `findByIdForUpdate`, Hibernate **did** issue the `SELECT ... FOR UPDATE` — the lock was genuinely taken — but returned the **already-cached instance** and discarded the freshly read column values. So the lock was held while the balance being reasoned about was stale, and the funds check ran against a value another transaction had already changed. Concurrent transfers lost updates on the source side.

**Why it was nearly invisible.** No exception. No deadlock. No constraint violation. The lock *was* acquired, so any test asserting "the transfer succeeded" passed. Per-operation outcome assertions cannot see this class of bug at all — only the invariant that total money is conserved caught it, and only under concurrency.

**Fix.** A scalar projection (`findCurrencyById`) that returns a `String` and materialises no entity, plus a trap note on `findByIdForUpdate` so nobody reintroduces it. The lesson generalises: *never load an entity in a transaction before locking it.*

### b) `Http403ForbiddenEntryPoint` returning 403 where 401 was correct

**Symptom.** Four authentication tests failed with `Status expected:<401> but was:<403>`.

**Mechanism.** `SecurityConfig` disables `httpBasic` and `formLogin` — correct for a token API, since neither should be reachable. But those are also what register an `AuthenticationEntryPoint`. With both gone, Spring Security has no authentication mechanism left to advertise and falls back to `Http403ForbiddenEntryPoint`, so **every request arriving without a token answered 403 instead of 401**.

**Why it matters.** 401 means "authenticate and try again" and is what tells a client its token is missing or expired, so it knows to log in or refresh. 403 means "you are authenticated and still not allowed" — give up. Returning 403 to an expired token drives a client into a permanent failure state over something a refresh would have fixed. The two are not interchangeable and the default gets it wrong in both directions.

**Fix.** An explicit `ProblemAuthenticationEntryPoint` (401) and `ProblemAccessDeniedHandler` (403). `ExceptionTranslationFilter` routes between them by asking whether the caller is authenticated, which is the only thing keeping the two statuses apart — both arrive as the same `AccessDeniedException` from `@PreAuthorize`.

### c) A composite unique over a nullable column enforcing nothing

**Symptom.** None. This one was caught by reasoning while writing the migration, not by a failing test — which is exactly why it is worth recording.

**Mechanism.** Scoping idempotency keys per caller means `UNIQUE (initiated_by_customer_id, idempotency_key)`. That column is nullable, because system-initiated movements have no human actor. **Postgres treats NULLs as distinct in a unique index by default**, so two rows with a NULL customer and the same key both satisfy the constraint. Idempotency would have silently stopped working for every system-initiated movement — no error, no collision, no test failure, just duplicate claims accumulating in the one code path nobody watches.

**Fix.** `UNIQUE NULLS NOT DISTINCT (...)` (Postgres 15+), which makes NULL compare equal to NULL so the system scope behaves like any other scope. The application-side lookup mirrors it with an explicit `is null` branch, because a derived query with a null parameter renders `= null` — never true — and would have failed to find those claims even with the constraint correct.

---

## Testing

**54 tests, 0 skipped**, across 12 test classes, all against **real PostgreSQL 16 via Testcontainers — never H2.**

That is not pedantry. Almost everything under test only exists in a real database: `SELECT ... FOR UPDATE` semantics, the deadlock detector and its `40P01` SQLSTATE, the way a duplicate-key insert blocks on an in-flight transaction before failing, `UNIQUE NULLS NOT DISTINCT`, and `NUMERIC(19,4)` exact-decimal arithmetic. H2's Postgres compatibility mode emulates the syntax but not the concurrency behaviour, so a suite passing on H2 would prove none of it.

| Area | Covers |
|---|---|
| `ConcurrencyTest` | 50 concurrent transfers on a fixed pool; conservation, exact split, and full ledger reconciliation |
| `OpposingTransferDeadlockTest` | 80 interleaved bidirectional transfers complete with zero deadlocks |
| `InsufficientFundsRollbackTest` | Rejection writes zero ledger rows; exact-boundary transfer still succeeds |
| `IdempotencyTest` | Sequential and 12-thread concurrent replay; one winner, and every loser gets 409 or the original result — never a raw duplicate-key error |
| `IdempotencyClaimStateTest` | Each claim state's replay rule, driven deterministically by seeding the state |
| `ClaimFenceTest` | Fence in isolation; takeover refused when ledger rows exist; stale-generation takeover rejected |
| `IdempotencyScopeTest` | Two callers share a key string concurrently and both succeed; key guessing cannot cross scopes |
| `TransferValidationTest` | Same-account, negative, zero and over-scaled amounts, currency mismatch — none consume a key |
| `AuthenticationTest` | Token issue/verify, expiry, tampering, disabled user, and byte-identical login failures |
| `CrossCustomerAccessTest` | Ownership across every account-scoped endpoint, both roles |
| `TransferAuthorizationTest` | Source-vs-destination ownership in both directions; audit principal recorded |
| `JwtSecretConfigurationTest` | Short secret fails at startup; secret never appears in `toString()` |

A single Postgres container is shared for the whole JVM via a static initialiser rather than `@Container`, which would start and stop a fresh database per test class.

---

## Known limitations

These are real and stated plainly rather than buried.

- **Only one system cash account (`SYSTEM-CASH-USD`), so non-USD accounts cannot be funded.** A EUR account can be opened, but depositing into it is itself a cross-currency movement and is rejected. Fixing this means a system cash account per currency.
- **No token revocation or refresh flow.** Access tokens are valid until they expire (15 minutes). The JWT filter re-reads the user on every request, so *disabling an account* takes effect immediately — but there is no way to revoke an individual token, and no refresh endpoint, so a client must re-authenticate when one expires.
- **No rate limiting on login.** Failure responses are byte-identical and timing-equalised against user enumeration, but nothing throttles repeated attempts. A real deployment needs per-IP and per-account backoff.
- **No FX.** Transfers between differing currencies are rejected outright rather than converted.
- **`AccountService.generateAccountNumber` retries on random collision** rather than using a dedicated Postgres sequence. Correct, but it does up to 10 reads under contention.
- **No pagination cursor on statements** — offset paging only, which drifts if entries are posted between page fetches.
