package com.example.banking.service;

import com.example.banking.domain.Account;
import com.example.banking.domain.AccountKind;
import com.example.banking.domain.MovementKind;
import com.example.banking.domain.MovementStatus;
import com.example.banking.exception.*;
import com.example.banking.repo.AccountRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Orchestrates money movements and owns the idempotency contract.
 *
 * <p>Deliberately <b>not</b> {@code @Transactional}. The duplicate-key path has to be
 * handled from outside the failed transaction: once Postgres raises a unique violation
 * the transaction is poisoned and marked rollback-only, so any attempt to recover by
 * querying from within it fails too. Splitting orchestration (here, no transaction) from
 * the claim ({@link IdempotencyClaimService}) and the execution
 * ({@link TransferExecutor}) lets each recovery read run in a clean transaction. It also
 * means every call into those beans goes through the Spring proxy, which self-invocation
 * inside one bean would bypass -- and a bypassed {@code @Transactional} would silently
 * run each repository call in its own transaction, destroying the all-or-nothing
 * guarantee the whole design rests on.
 */
@Service
public class TransferService {

    /** Currency of the SYSTEM cash account seeded by V1__baseline.sql. */
    private static final String SYSTEM_CASH_ACCOUNT = "SYSTEM-CASH-USD";

    /**
     * Bounds the claim-resolution loop. Each iteration is driven by another caller
     * winning a race, so in practice it runs once, occasionally twice. A bound turns a
     * pathological livelock into a clear error instead of a hung request.
     */
    private static final int MAX_CLAIM_ATTEMPTS = 5;

    private final TransferExecutor executor;
    private final IdempotencyClaimService claims;
    private final AccountRepository accounts;
    private final Duration claimTimeout;

    public TransferService(TransferExecutor executor,
                           IdempotencyClaimService claims,
                           AccountRepository accounts,
                           @Value("${banking.idempotency.claim-timeout:PT60S}") Duration claimTimeout) {
        this.executor = executor;
        this.claims = claims;
        this.accounts = accounts;
        this.claimTimeout = claimTimeout;
    }

    /*
     * Every public entry point takes the initiating principal as its FIRST parameter, and
     * the "AsSystem" variants are named rather than defaulted.
     *
     * That is deliberate ergonomics. The principal both scopes the idempotency key and
     * forms the audit trail, so a caller that omits it is not choosing a sensible default
     * -- it is filing the movement as unattributable and putting the key in the shared
     * system scope. An overload that quietly accepted null would make that the easiest
     * thing to write from a controller, which is exactly where it must never happen.
     */

    /** POST /api/v1/transfers -- Idempotency-Key is supplied by the client. */
    public MovementResult transfer(Long initiatedByCustomerId, String idempotencyKey,
                                   Long sourceAccountId, Long destinationAccountId, BigDecimal amount) {
        return runIdempotent(new MovementCommand(idempotencyKey, MovementKind.TRANSFER,
                sourceAccountId, destinationAccountId, amount, initiatedByCustomerId));
    }

    /**
     * POST /api/v1/accounts/{id}/deposits.
     *
     * Modelled as a transfer out of the bank's cash account into the customer's, so it
     * writes the same paired debit/credit as any other movement.
     */
    public MovementResult deposit(Long initiatedByCustomerId, String idempotencyKey,
                                  Long accountId, BigDecimal amount) {
        return runIdempotent(new MovementCommand(orGenerate(idempotencyKey), MovementKind.DEPOSIT,
                systemCashAccountId(), accountId, amount, initiatedByCustomerId));
    }

    /** POST /api/v1/accounts/{id}/withdrawals -- the reverse of a deposit. */
    public MovementResult withdraw(Long initiatedByCustomerId, String idempotencyKey,
                                   Long accountId, BigDecimal amount) {
        return runIdempotent(new MovementCommand(orGenerate(idempotencyKey), MovementKind.WITHDRAWAL,
                accountId, systemCashAccountId(), amount, initiatedByCustomerId));
    }

    /**
     * Movements with no human actor: test fixtures today, scheduled postings later.
     * Their keys live in the shared system scope, which UNIQUE NULLS NOT DISTINCT keeps
     * meaningful. Never reachable from a controller.
     */
    public MovementResult transferAsSystem(String idempotencyKey, Long sourceAccountId,
                                           Long destinationAccountId, BigDecimal amount) {
        return transfer(null, idempotencyKey, sourceAccountId, destinationAccountId, amount);
    }

    public MovementResult depositAsSystem(String idempotencyKey, Long accountId, BigDecimal amount) {
        return deposit(null, idempotencyKey, accountId, amount);
    }

    /**
     * Runs a movement at most once per idempotency key.
     *
     * <p>The record's status decides what a replay gets:
     * <ul>
     *   <li><b>COMPLETED</b> -- the original result, flagged as a replay. Money moved
     *       once, and it moved on the first call.</li>
     *   <li><b>CLAIMED and fresh</b> -- 409 Conflict. This is the case Phase 1 could not
     *       express. The winner is still in flight, so the honest answer is neither
     *       success (money may not have moved) nor a 500 (nothing is broken); it is
     *       "ask again shortly". The loser must never see the raw duplicate-key
     *       exception, which is a schema leak and reads as a server fault.</li>
     *   <li><b>CLAIMED and stale</b> -- the owner crashed between claiming and executing.
     *       Taken over, so a dead process cannot wedge a key forever.</li>
     *   <li><b>FAILED</b> -- the movement was attempted and rejected, and the ledger is
     *       untouched, so a fresh attempt on the same key is legitimate.</li>
     * </ul>
     *
     * <p>The lookup at the top of the loop is a fast path, not the correctness mechanism.
     * On its own it would be a check-then-act race; the UNIQUE index on idempotency_key
     * is what actually serialises concurrent first-attempts.
     */
    private MovementResult runIdempotent(MovementCommand rawCommand) {
        // Validate BEFORE claiming. A malformed request must not consume an idempotency
        // key -- otherwise a client that sent a typo would have to invent a new key to
        // retry the request it meant to send.
        validate(rawCommand);

        // Canonicalise once, so the fingerprint, the stored amount and the posted amount
        // are all computed from the same value.
        MovementCommand command = rawCommand.normalised();
        String fingerprint = RequestFingerprint.of(command);

        for (int attempt = 0; attempt < MAX_CLAIM_ATTEMPTS; attempt++) {
            Optional<ClaimState> existing =
                    claims.findState(command.initiatedByCustomerId(), command.idempotencyKey());

            if (existing.isPresent()) {
                ClaimState state = existing.get();

                // Applied on EVERY replay, whatever the record's status. A key that was
                // used for a different request cannot be answered with this one's result
                // and cannot be retried under this one's parameters.
                if (!state.matches(fingerprint)) {
                    throw new IdempotencyKeyReuseException(command.idempotencyKey());
                }

                Optional<MovementResult> resolved = resolveExisting(state, command);
                if (resolved.isPresent()) {
                    return resolved.get();
                }
                // Takeover lost to another caller; re-read and decide again.
                continue;
            }

            try {
                ClaimTicket ticket = claims.createClaim(command, fingerprint, Instant.now());
                return executeClaimed(ticket, command);
            } catch (DataIntegrityViolationException lostTheRace) {
                // Someone else claimed this key first. Their claim is committed by the
                // time this exception surfaces -- Postgres only converts the index wait
                // into a violation once the conflicting transaction ends -- so the next
                // iteration is guaranteed to find it rather than racing it.
                if (attempt == MAX_CLAIM_ATTEMPTS - 1) {
                    throw new IdempotencyConflictException(command.idempotencyKey());
                }
            }
        }

        throw new IdempotencyConflictException(command.idempotencyKey());
    }

    /**
     * Decides what to do about an existing record.
     *
     * @return the result to return to the caller, or empty if this caller tried to take
     *         the claim over and lost, in which case the state must be re-read
     */
    private Optional<MovementResult> resolveExisting(ClaimState state, MovementCommand command) {
        Instant now = Instant.now();

        return switch (state.status()) {
            case COMPLETED -> Optional.of(
                    executor.findCompletedById(state.id())
                            .map(MovementResult::asReplay)
                            .orElseThrow(() -> new IllegalStateException(
                                    "Movement " + state.id() + " is COMPLETED but has no ledger entries")));

            case CLAIMED -> {
                if (!state.isPastClaimTimeout(now, claimTimeout)) {
                    throw new IdempotencyConflictException(command.idempotencyKey());
                }
                // The clock says the owner is dead. Before believing it, ask the database
                // whether money already moved under this claim. If it did, the record is
                // in a state that should be unreachable, and the safe reading is "a
                // transfer happened and its bookkeeping is broken", never "nothing
                // happened, go again". Refuse and let a human look.
                //
                // This is advisory -- the authoritative NOT EXISTS lives inside the
                // takeover UPDATE -- but checking here turns a silent five-iteration spin
                // into an immediate, explicable conflict.
                if (claims.hasLedgerEntries(state.id())) {
                    throw new IdempotencyConflictException(command.idempotencyKey());
                }
                yield claims.takeOverAbandoned(state, now.minus(claimTimeout), now)
                        .map(ticket -> executeClaimed(ticket, command));
            }

            case FAILED -> {
                if (claims.hasLedgerEntries(state.id())) {
                    throw new IdempotencyConflictException(command.idempotencyKey());
                }
                yield claims.takeOverFailed(state, now)
                        .map(ticket -> executeClaimed(ticket, command));
            }
        };
    }

    /**
     * Runs the movement against an owned claim, marking the claim FAILED if it is
     * rejected.
     *
     * {@link StaleClaimException} is deliberately excluded from the FAILED marking. It
     * means this caller was superseded, so the claim now belongs to someone else and
     * stamping FAILED on it would release a key that is not free. The fence on
     * {@code failClaim} would reject the write anyway; skipping it keeps the intent
     * explicit rather than relying on the write to be harmlessly ignored.
     *
     * The {@code markFailed} call runs in its own transaction, after the execution
     * transaction has already rolled back. It has to: the money transaction is gone by
     * then, so a failure written inside it would have been rolled back too.
     */
    private MovementResult executeClaimed(ClaimTicket ticket, MovementCommand command) {
        try {
            return executor.execute(ticket, command);
        } catch (StaleClaimException superseded) {
            // Another attempt owns this key now. Surface it as a conflict: the caller
            // should re-read, not treat this as a server fault.
            throw new IdempotencyConflictException(command.idempotencyKey());
        } catch (RuntimeException failure) {
            claims.markFailed(ticket, failure);
            throw failure;
        }
    }

    /**
     * Cheap invariants that can be checked without holding a lock.
     *
     * Currency is safe to compare here because {@code Account.currency} is immutable
     * (mapped {@code updatable = false}) -- it cannot change between this check and the
     * locked one. The check is repeated under the locks in {@link TransferExecutor}
     * anyway, since that method is the sole door to the money and must not rely on its
     * caller having validated anything.
     */
    private void validate(MovementCommand command) {
        BigDecimal amount = command.amount();
        if (amount == null) {
            throw new InvalidAmountException(null, "amount is required");
        }
        // A negative amount would otherwise sail past the funds check and reverse the
        // transfer's direction: post(DEBIT, -100) credits the source. The signum guard
        // is what stops "transfer -100 from their account to mine" being a withdrawal
        // from someone else's account.
        if (amount.signum() <= 0) {
            throw new InvalidAmountException(amount, "must be strictly positive");
        }
        if (amount.scale() > Account.MONEY_SCALE) {
            throw new InvalidAmountException(amount,
                    "at most " + Account.MONEY_SCALE + " decimal places are supported");
        }

        // Same-account transfers would ask for the same row lock twice under the min/max
        // ordering. Harmless in isolation -- the second acquisition is a no-op and the
        // paired debit/credit nets to zero -- but it is a meaningless movement that
        // writes two ledger rows and burns a key, so reject it outright.
        if (command.sourceAccountId().equals(command.destinationAccountId())) {
            throw new SameAccountTransferException(command.sourceAccountId());
        }

        String sourceCurrency = currencyOf(command.sourceAccountId());
        String destinationCurrency = currencyOf(command.destinationAccountId());
        if (!sourceCurrency.equals(destinationCurrency)) {
            throw new CurrencyMismatchException(sourceCurrency, destinationCurrency);
        }
    }

    private String currencyOf(Long accountId) {
        return accounts.findCurrencyById(accountId)
                .orElseThrow(() -> new AccountNotFoundException(accountId));
    }

    private Long systemCashAccountId() {
        return accounts.findByAccountNumber(SYSTEM_CASH_ACCOUNT)
                .filter(a -> a.getKind() == AccountKind.SYSTEM)
                .map(Account::getId)
                .orElseThrow(() -> new IllegalStateException(
                        "System cash account " + SYSTEM_CASH_ACCOUNT
                                + " is missing; V1__baseline.sql should have seeded it"));
    }

    /**
     * Teller-initiated deposits and withdrawals are not required to carry a key. They
     * still get one, because idempotency_key is NOT NULL and UNIQUE -- a generated UUID
     * means those movements simply never replay.
     */
    private String orGenerate(String idempotencyKey) {
        return idempotencyKey != null && !idempotencyKey.isBlank()
                ? idempotencyKey
                : "gen-" + UUID.randomUUID();
    }
}
