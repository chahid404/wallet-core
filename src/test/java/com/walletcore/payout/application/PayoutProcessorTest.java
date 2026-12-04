package com.walletcore.payout.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.walletcore.TestClock;
import com.walletcore.TestPostgres;
import com.walletcore.ledger.domain.Money;
import com.walletcore.payout.domain.BankSubmitOutcome;
import com.walletcore.payout.domain.Payout;
import com.walletcore.payout.domain.PayoutFailureReason;
import com.walletcore.payout.domain.PayoutStatus;
import com.walletcore.payout.infrastructure.ScriptedBank;
import com.walletcore.wallet.application.Wallets;
import com.walletcore.wallet.domain.Wallet;

import io.micrometer.core.instrument.MeterRegistry;

@SpringBootTest
@Import({TestPostgres.Config.class, ScriptedBank.Config.class})
class PayoutProcessorTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final String DESTINATION = "IBAN-1";
    private static final String RECEIVER = "IBAN-RECEIVER-7";
    private static final long SMALLEST_UNIQUE_AMOUNT = 100_000;
    private static final long LARGEST_UNIQUE_AMOUNT = 1_000_000_000;
    private static final Duration RECONCILIATION_THRESHOLD = Duration.ofMinutes(2);
    private static final Duration BASE_DELAY = Duration.ofSeconds(2);
    private static final Duration LONGEST_FIRST_BACKOFF = Duration.ofMillis(2400);
    private static final Duration LONGER_THAN_ANY_BACKOFF = Duration.ofMinutes(6);
    private static final int MAX_ATTEMPTS = 5;
    private static final int MAX_DRAIN_CALLS = 10_000;
    private static final long TIMEOUT_SECONDS = 60;
    private static final long LOCKED_LOOP_TIMEOUT_SECONDS = 20;
    private static final int WORKER_ROUNDS = 50;
    private static final int WORKER_THREADS = 8;
    private static final int PAYOUTS_PER_WALLET = 100;
    private static final int TRANSFER_THREADS_PER_DIRECTION = 4;
    private static final int TRANSFERS_PER_THREAD = 50;
    private static final int DRAIN_THREADS = 4;
    private static final long FORWARD_AMOUNT = 3;
    private static final long BACKWARD_AMOUNT = 2;
    private static final long PAYOUT_AMOUNT = 10;
    private static final long OPENING_BALANCE = 10_000;

    @Autowired
    ApplicationContext context;

    @Autowired
    PayoutProcessor processor;

    @Autowired
    Payouts payouts;

    @Autowired
    Wallets wallets;

    @Autowired
    ScriptedBank bank;

    @Autowired
    TestClock clock;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    MeterRegistry meters;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    void theScheduledJobsAreOffInTests() {
        assertThat(context.getBeansOfType(PayoutJobs.class)).isEmpty();
    }

    @Test
    void anAcceptedPayoutSettles() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);

        drain();

        Payout stored = payouts.get(payout.id());
        assertThat(stored.status()).isEqualTo(PayoutStatus.SETTLED);
        assertThat(stored.attempts()).isEqualTo(1);
        assertThat(stored.nextActionAt()).isNull();
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(700));
        assertThat(availableEntries(wallet)).hasSize(2);
    }

    @Test
    void anAcceptedPayoutMovesItsMoneyFromClearingToTheBank() {
        long amount = ThreadLocalRandom.current().nextLong(SMALLEST_UNIQUE_AMOUNT, LARGEST_UNIQUE_AMOUNT);
        Wallet wallet = fundedWallet(amount);
        Payout payout = payouts.request(wallet.id(), sar(amount), DESTINATION);

        drain();

        assertThat(payouts.get(payout.id()).status()).isEqualTo(PayoutStatus.SETTLED);
        UUID settlementId = jdbc.sql("""
                select t.id from ledger_transaction t
                where t.type = 'PAYOUT_SETTLEMENT'
                  and exists (select 1 from ledger_entry e where e.transaction_id = t.id and e.amount = ?)""")
                .param(amount).query(UUID.class).single();
        assertThat(legsOf(settlementId)).containsExactlyInAnyOrder(
                new Leg(systemAccount("PAYOUT_CLEARING"), -amount), new Leg(systemAccount("BANK"), amount));
    }

    @Test
    void aRejectedPayoutFailsAndIsRefunded() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmits(payout.id(), BankSubmitOutcome.REJECTED);

        drain();

        Payout stored = payouts.get(payout.id());
        assertThat(stored.status()).isEqualTo(PayoutStatus.FAILED);
        assertThat(stored.failureReason()).isEqualTo(PayoutFailureReason.REJECTED_BY_BANK);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(1000));
        List<Map<String, Object>> entries = availableEntries(wallet);
        assertThat(entries).hasSize(3);
        assertThat(entries.get(2)).containsEntry("amount", 300L).containsEntry("type", "PAYOUT_REFUND");
        UUID refundId = jdbc.sql("""
                select t.id from ledger_transaction t join ledger_entry e on e.transaction_id = t.id
                where t.type = 'PAYOUT_REFUND' and e.account_id = ?""")
                .param(wallet.availableAccountId()).query(UUID.class).single();
        assertThat(legsOf(refundId)).containsExactlyInAnyOrder(
                new Leg(systemAccount("PAYOUT_CLEARING"), -300), new Leg(wallet.availableAccountId(), 300));
    }

    @Test
    void aPayoutTheBankDidNotProcessIsRetriedAfterTheBackoff() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmits(payout.id(), BankSubmitOutcome.NOT_PROCESSED, BankSubmitOutcome.ACCEPTED);
        Instant beforeFirstAttempt = clock.instant();

        drain();

        Payout waiting = payouts.get(payout.id());
        assertThat(waiting.status()).isEqualTo(PayoutStatus.REQUESTED);
        assertThat(waiting.attempts()).isEqualTo(1);
        assertThat(waiting.nextActionAt()).isBetween(beforeFirstAttempt.plus(BASE_DELAY),
                beforeFirstAttempt.plus(LONGEST_FIRST_BACKOFF));
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(700));

        drain();

        assertThat(payouts.get(payout.id())).isEqualTo(waiting);
        assertThat(bank.submitCalls(payout.id())).isEqualTo(1);

        clock.advance(LONGEST_FIRST_BACKOFF);
        drain();

        Payout settled = payouts.get(payout.id());
        assertThat(settled.status()).isEqualTo(PayoutStatus.SETTLED);
        assertThat(settled.attempts()).isEqualTo(2);
        assertThat(bank.submitCalls(payout.id())).isEqualTo(2);
    }

    @Test
    void afterTheLastAttemptThePayoutFailsAndIsRefunded() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmits(payout.id(), notProcessed(MAX_ATTEMPTS));

        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            clock.advance(LONGER_THAN_ANY_BACKOFF);
            drain();
        }

        Payout stored = payouts.get(payout.id());
        assertThat(stored.status()).isEqualTo(PayoutStatus.FAILED);
        assertThat(stored.failureReason()).isEqualTo(PayoutFailureReason.ATTEMPTS_EXHAUSTED);
        assertThat(stored.attempts()).isEqualTo(MAX_ATTEMPTS);
        assertThat(bank.submitCalls(payout.id())).isEqualTo(MAX_ATTEMPTS);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(1000));
    }

    @Test
    void aTimeoutLeavesThePayoutProcessingWithoutRefundOrRetry() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmitTimeout(payout.id());
        Instant beforeTheAttempt = clock.instant();

        drain();

        Payout stored = payouts.get(payout.id());
        assertThat(stored.status()).isEqualTo(PayoutStatus.PROCESSING);
        assertThat(stored.attempts()).isEqualTo(1);
        assertThat(stored.nextActionAt()).isEqualTo(beforeTheAttempt.plus(RECONCILIATION_THRESHOLD));
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(700));

        clock.advance(Duration.ofMinutes(1));
        drain();

        assertThat(payouts.get(payout.id())).isEqualTo(stored);
        assertThat(bank.submitCalls(payout.id())).isEqualTo(1);
    }

    @Test
    void aTimeoutDoesNotStopTheWorkerFromTakingTheNextPayout() {
        Wallet wallet = fundedWallet(1000);
        Payout timedOut = payouts.request(wallet.id(), sar(300), DESTINATION);
        clock.advance(Duration.ofMillis(1));
        Payout next = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmitTimeout(timedOut.id());

        drain();

        assertThat(payouts.get(timedOut.id()).status()).isEqualTo(PayoutStatus.PROCESSING);
        assertThat(payouts.get(next.id()).status()).isEqualTo(PayoutStatus.SETTLED);
    }

    @Test
    void aRetryIsCountedAsRequested() {
        drain();
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmits(payout.id(), BankSubmitOutcome.NOT_PROCESSED);
        double requestedBefore = transitions(PayoutStatus.REQUESTED);

        drain();

        assertThat(payouts.get(payout.id()).status()).isEqualTo(PayoutStatus.REQUESTED);
        assertThat(transitions(PayoutStatus.REQUESTED) - requestedBefore).isEqualTo(1.0);
    }

    @Test
    void theWorkerRefusesToRunInsideATransaction() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);

        assertThatThrownBy(() -> new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> processor.processOneDuePayout()))
                .isInstanceOf(IllegalStateException.class);

        assertThat(payouts.get(payout.id()).status()).isEqualTo(PayoutStatus.REQUESTED);
        assertThat(bank.submitCalls(payout.id())).isZero();
    }

    @Test
    void theBankIsCalledWithNoTransactionOpen() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);

        drain();

        assertThat(bank.transactionActiveDuringSubmits(payout.id())).containsExactly(false);
    }

    @Test
    void everyAttemptUsesThePayoutIdAsTheBankReference() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), RECEIVER);
        bank.scriptSubmits(payout.id(), BankSubmitOutcome.NOT_PROCESSED, BankSubmitOutcome.ACCEPTED);

        drain();
        clock.advance(LONGEST_FIRST_BACKOFF);
        drain();

        assertThat(bank.submits(payout.id())).containsExactly(
                new ScriptedBank.Submit(sar(300), RECEIVER, false), new ScriptedBank.Submit(sar(300), RECEIVER, false));
    }

    @Test
    void twoWorkersNeverSubmitOnePayoutTwice() throws Exception {
        Wallet wallet = fundedWallet(OPENING_BALANCE);
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(WORKER_THREADS);
        try {
            for (int round = 0; round < WORKER_ROUNDS; round++) {
                Payout payout = payouts.request(wallet.id(), sar(PAYOUT_AMOUNT), DESTINATION);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> done = new ArrayList<>();
                for (int i = 0; i < WORKER_THREADS; i++) {
                    done.add(pool.submit(() -> record(failures, start, this::drain)));
                }
                start.countDown();
                for (Future<?> future : done) {
                    future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                }

                assertThat(bank.submitCalls(payout.id())).as("submits in round %d", round).isEqualTo(1);
                Payout stored = payouts.get(payout.id());
                assertThat(stored.attempts()).isEqualTo(1);
                assertThat(stored.status()).isEqualTo(PayoutStatus.SETTLED);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(failures).isEmpty();
    }

    @Test
    void theWorkerSkipsAPayoutLockedByAnotherTransaction() throws Exception {
        Wallet wallet = fundedWallet(1000);
        Payout locked = payouts.request(wallet.id(), sar(300), DESTINATION);
        Payout free = payouts.request(wallet.id(), sar(300), DESTINATION);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (Connection holder = TestPostgres.dataSource().getConnection()) {
            holder.setAutoCommit(false);
            lockPayoutRow(holder, locked.id());

            worker.submit(this::drain).get(LOCKED_LOOP_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            assertThat(payouts.get(free.id()).status()).isEqualTo(PayoutStatus.SETTLED);
            assertThat(payouts.get(locked.id()).status()).isEqualTo(PayoutStatus.REQUESTED);
            holder.rollback();

            worker.submit(this::drain).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

            assertThat(payouts.get(locked.id()).status()).isEqualTo(PayoutStatus.SETTLED);
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void refundsRunAgainstParallelTransfersWithoutDeadlock() throws Exception {
        Wallet walletA = fundedWallet(OPENING_BALANCE);
        Wallet walletB = fundedWallet(OPENING_BALANCE);
        List<UUID> payoutIds = new ArrayList<>();
        for (int i = 0; i < PAYOUTS_PER_WALLET; i++) {
            payoutIds.add(rejectedPayout(walletA).id());
            payoutIds.add(rejectedPayout(walletB).id());
        }
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        AtomicInteger completedTransfers = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2 * TRANSFER_THREADS_PER_DIRECTION + DRAIN_THREADS);
        try {
            List<Future<?>> done = new ArrayList<>();
            for (int i = 0; i < TRANSFER_THREADS_PER_DIRECTION; i++) {
                done.add(pool.submit(() -> record(failures, start, () -> repeatTransfers(
                        completedTransfers, walletA, walletB, FORWARD_AMOUNT))));
                done.add(pool.submit(() -> record(failures, start, () -> repeatTransfers(
                        completedTransfers, walletB, walletA, BACKWARD_AMOUNT))));
            }
            for (int i = 0; i < DRAIN_THREADS; i++) {
                done.add(pool.submit(() -> record(failures, start, this::drain)));
            }
            start.countDown();
            for (Future<?> future : done) {
                future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(failures.size()).as(() -> failures.size() + " failed, first: " + describe(failures.get(0)))
                .isZero();
        long transfersPerDirection = (long) TRANSFER_THREADS_PER_DIRECTION * TRANSFERS_PER_THREAD;
        assertThat(completedTransfers).hasValue((int) (2 * transfersPerDirection));
        assertThat(payoutIds).allSatisfy(id -> assertThat(payouts.get(id).status()).isEqualTo(PayoutStatus.FAILED));
        long netForwardFlow = transfersPerDirection * (FORWARD_AMOUNT - BACKWARD_AMOUNT);
        assertThat(wallets.get(walletA.id()).available()).isEqualTo(sar(OPENING_BALANCE - netForwardFlow));
        assertThat(wallets.get(walletB.id()).available()).isEqualTo(sar(OPENING_BALANCE + netForwardFlow));
    }

    @Test
    void workerTransitionsAreCounted() {
        drain();
        double processingBefore = transitions(PayoutStatus.PROCESSING);
        double settledBefore = transitions(PayoutStatus.SETTLED);
        double failedBefore = transitions(PayoutStatus.FAILED);
        Wallet wallet = fundedWallet(1000);
        payouts.request(wallet.id(), sar(300), DESTINATION);
        rejectedPayout(wallet);

        drain();

        assertThat(transitions(PayoutStatus.PROCESSING) - processingBefore).isEqualTo(2.0);
        assertThat(transitions(PayoutStatus.SETTLED) - settledBefore).isEqualTo(1.0);
        assertThat(transitions(PayoutStatus.FAILED) - failedBefore).isEqualTo(1.0);
    }

    private Payout rejectedPayout(Wallet wallet) {
        Payout payout = payouts.request(wallet.id(), sar(PAYOUT_AMOUNT), DESTINATION);
        bank.scriptSubmits(payout.id(), BankSubmitOutcome.REJECTED);
        return payout;
    }

    private void drain() {
        int calls = 0;
        while (processor.processOneDuePayout()) {
            assertThat(++calls).as("calls to the worker").isLessThanOrEqualTo(MAX_DRAIN_CALLS);
        }
    }

    private void repeatTransfers(AtomicInteger completedTransfers, Wallet from, Wallet to, long amount) {
        for (int i = 0; i < TRANSFERS_PER_THREAD; i++) {
            wallets.transfer(from.id(), to.id(), sar(amount));
            completedTransfers.incrementAndGet();
        }
    }

    private List<Map<String, Object>> availableEntries(Wallet wallet) {
        return jdbc.sql("""
                select e.amount, t.type from ledger_entry e join ledger_transaction t on t.id = e.transaction_id
                where e.account_id = ? order by e.id""")
                .param(wallet.availableAccountId()).query().listOfRows();
    }

    private List<Leg> legsOf(UUID transactionId) {
        return jdbc.sql("select account_id, amount from ledger_entry where transaction_id = ?")
                .param(transactionId)
                .query((rs, row) -> new Leg(rs.getObject("account_id", UUID.class), rs.getLong("amount"))).list();
    }

    private UUID systemAccount(String code) {
        return jdbc.sql("select id from account where system_code = ? and currency = 'SAR'")
                .param(code).query(UUID.class).single();
    }

    private double transitions(PayoutStatus status) {
        return meters.counter("payout.transitions", "status", status.name()).count();
    }

    private record Leg(UUID accountId, long amount) {
    }

    private static BankSubmitOutcome[] notProcessed(int times) {
        BankSubmitOutcome[] outcomes = new BankSubmitOutcome[times];
        Arrays.fill(outcomes, BankSubmitOutcome.NOT_PROCESSED);
        return outcomes;
    }

    private static void record(List<Throwable> failures, CountDownLatch start, Runnable body) {
        try {
            if (!start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("start signal not received within " + TIMEOUT_SECONDS + " s");
            }
            body.run();
        } catch (Throwable t) {
            failures.add(t);
        }
    }

    private static void lockPayoutRow(Connection connection, UUID payoutId) throws SQLException {
        try (PreparedStatement lock = connection.prepareStatement("select id from payout where id = ? for update")) {
            lock.setObject(1, payoutId);
            lock.executeQuery().close();
        }
    }

    private static String describe(Throwable failure) {
        String sqlState = "none";
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException) {
                sqlState = sqlException.getSQLState();
                break;
            }
        }
        return failure.getClass().getSimpleName() + ": " + failure.getMessage() + " (SQLSTATE " + sqlState + ")";
    }

    private Wallet fundedWallet(long minorUnits) {
        Wallet wallet = wallets.create("holder", SAR).wallet();
        wallets.topUp(wallet.id(), sar(minorUnits));
        return wallet;
    }

    private static Money sar(long minorUnits) {
        return new Money(minorUnits, SAR);
    }
}
