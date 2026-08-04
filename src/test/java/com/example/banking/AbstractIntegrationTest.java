package com.example.banking;

import com.example.banking.domain.Account;
import com.example.banking.domain.Customer;
import com.example.banking.domain.Role;
import com.example.banking.repo.AccountRepository;
import com.example.banking.repo.LedgerEntryRepository;
import com.example.banking.repo.ReconciliationBreak;
import com.example.banking.repo.TransferRequestRepository;
import com.example.banking.service.AccountService;
import com.example.banking.service.TransferService;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every test in this suite runs against a real PostgreSQL 16 instance, never H2.
 *
 * That is not pedantry. The behaviour under test only exists in a real database:
 * {@code SELECT ... FOR UPDATE} semantics, the deadlock detector and its 40P01
 * SQLSTATE, how a duplicate-key insert blocks on an in-flight transaction before
 * failing, and NUMERIC(19,4) exact-decimal arithmetic. H2's Postgres compatibility mode
 * emulates the syntax but not the concurrency behaviour, so a suite that passed on H2
 * would prove nothing about any of the five properties below.
 */
@SpringBootTest
public abstract class AbstractIntegrationTest {

    /**
     * One container for the whole JVM, started from a static initialiser rather than
     * with {@code @Container}, which would start and stop a fresh Postgres per test
     * class. Testcontainers' Ryuk sidecar removes it when the JVM exits.
     */
    protected static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    static {
        POSTGRES.start();
    }

    /**
     * A test-only signing secret. The application deliberately has no default for
     * {@code banking.security.jwt.secret}, so it must be supplied here or the context
     * will not start -- which is the behaviour under test in
     * {@code JwtSecretConfigurationTest}.
     */
    protected static final String TEST_JWT_SECRET =
            "test-only-signing-secret-at-least-32-bytes-long";

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("banking.security.jwt.secret", () -> TEST_JWT_SECRET);
    }

    @Autowired
    protected AccountService accountService;

    @Autowired
    protected TransferService transferService;

    @Autowired
    protected AccountRepository accountRepository;

    @Autowired
    protected LedgerEntryRepository ledgerRepository;

    @Autowired
    protected TransferRequestRepository transferRequestRepository;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected org.springframework.transaction.PlatformTransactionManager transactionManager;

    /**
     * Runs work in a transaction.
     *
     * Needed when a test drives a {@code @Modifying} repository method directly to probe
     * a fence: those require an active transaction, and a test method has none.
     */
    protected <T> T inTransaction(java.util.function.Supplier<T> work) {
        return new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                .execute(status -> work.get());
    }

    /**
     * Truncates business data between tests while leaving the Flyway-seeded SYSTEM
     * customer and cash account in place, and resets the cash account's balance so each
     * test starts from a globally balanced ledger.
     */
    @BeforeEach
    void resetDatabase() {
        jdbc.execute("DELETE FROM ledger_entry");
        jdbc.execute("DELETE FROM transfer_request");
        jdbc.execute("DELETE FROM account WHERE kind = 'CUSTOMER'");
        jdbc.execute("DELETE FROM customer WHERE role <> 'SYSTEM'");
        jdbc.execute("UPDATE account SET balance = 0 WHERE kind = 'SYSTEM'");
    }

    /** Opens an account at zero and funds it with a real deposit, so the ledger balances. */
    protected Account accountWithBalance(BigDecimal openingFunds) {
        Customer customer = accountService.createCustomer(
                "Test " + UUID.randomUUID(),
                UUID.randomUUID() + "@example.test",
                "not-a-real-hash",
                Role.CUSTOMER);

        Account account = accountService.openAccount(customer.getId(), "USD");

        if (openingFunds.signum() > 0) {
            transferService.depositAsSystem("seed-" + UUID.randomUUID(), account.getId(), openingFunds);
        }
        return accountRepository.findById(account.getId()).orElseThrow();
    }

    protected BigDecimal balanceOf(Long accountId) {
        return accountRepository.findById(accountId).orElseThrow().getBalance();
    }

    protected static BigDecimal money(String value) {
        return new BigDecimal(value).setScale(Account.MONEY_SCALE, java.math.RoundingMode.UNNECESSARY);
    }

    /**
     * Submits {@code tasks} to a fixed thread pool and releases them all at once on a
     * start gate, so they genuinely collide instead of trickling through one at a time.
     *
     * @return everything the tasks threw; empty means they all succeeded
     */
    protected List<Throwable> runConcurrently(int threads, List<Runnable> tasks) throws InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(tasks.size());
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());

        try {
            for (Runnable task : tasks) {
                pool.submit(() -> {
                    try {
                        startGate.await();
                        task.run();
                    } catch (Throwable t) {
                        failures.add(t);
                    } finally {
                        finished.countDown();
                    }
                });
            }

            startGate.countDown();

            // A timeout here means a lock was acquired and never released -- which is
            // exactly the failure mode the ascending-id ordering rule exists to prevent.
            boolean allDone = finished.await(60, TimeUnit.SECONDS);
            if (!allDone) {
                throw new AssertionError("Tasks did not finish within 60s; suspect a lock that was never released");
            }
        } finally {
            pool.shutdownNow();
        }
        return failures;
    }

    /** Proof that materialised balance == SUM(ledger) for every account, and that the ledger nets to zero. */
    protected void assertLedgerReconciles() {
        List<ReconciliationBreak> breaks = accountService.reconcile();
        assertThat(breaks)
                .as("materialised balance must equal the sum of ledger entries for every account")
                .isEmpty();

        assertThat(ledgerRepository.sumSignedAcrossAllAccounts())
                .as("double entry: total credits must exactly cancel total debits")
                .isEqualByComparingTo(BigDecimal.ZERO);

        assertNoClaimedMovementHasLedgerEntries();
    }

    /**
     * The invariant that the whole takeover design leans on.
     *
     * Because the CLAIMED to COMPLETED flip happens in the same transaction as the ledger
     * writes, a record cannot be observed as CLAIMED while entries exist against it. The
     * takeover path treats "ledger entries exist" as proof that money already moved and
     * refuses on that basis, so if this invariant ever broke, takeover would start
     * refusing legitimate recoveries -- or, worse, a future refactor that split the
     * transaction would make the state reachable and nothing else would notice.
     *
     * Folded into the reconciliation assertion so every test that checks the books also
     * checks this, rather than it being one test's responsibility to remember.
     */
    protected void assertNoClaimedMovementHasLedgerEntries() {
        Integer offenders = jdbc.queryForObject("""
                SELECT count(*) FROM transfer_request t
                 WHERE t.status = 'CLAIMED'
                   AND EXISTS (SELECT 1 FROM ledger_entry l WHERE l.transfer_id = t.id)
                """, Integer.class);

        assertThat(offenders)
                .as("no CLAIMED movement may have ledger entries: the status flip and the "
                        + "entries commit in one transaction, so this state is unreachable")
                .isZero();
    }
}

