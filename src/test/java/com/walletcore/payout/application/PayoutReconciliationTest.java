package com.walletcore.payout.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.walletcore.TestClock;
import com.walletcore.TestPostgres;
import com.walletcore.ledger.domain.Money;
import com.walletcore.payout.domain.BankPaymentStatus;
import com.walletcore.payout.domain.BankSubmitOutcome;
import com.walletcore.payout.domain.Payout;
import com.walletcore.payout.domain.PayoutFailureReason;
import com.walletcore.payout.domain.PayoutStatus;
import com.walletcore.payout.infrastructure.PayoutRepository;
import com.walletcore.payout.infrastructure.ScriptedBank;
import com.walletcore.wallet.application.Wallets;
import com.walletcore.wallet.domain.Wallet;

@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
@Import({TestPostgres.Config.class, ScriptedBank.Config.class})
class PayoutReconciliationTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final String DESTINATION = "IBAN-1";
    private static final Duration RECONCILIATION_THRESHOLD = Duration.ofMinutes(2);
    private static final Duration BASE_DELAY = Duration.ofSeconds(2);
    private static final Duration LONGEST_FIRST_BACKOFF = Duration.ofMillis(2400);
    private static final Duration LONGER_THAN_FIRST_BACKOFF = Duration.ofSeconds(3);
    private static final int MAX_ATTEMPTS = 5;
    private static final long SMALLEST_UNIQUE_AMOUNT = 100_000;
    private static final long LARGEST_UNIQUE_AMOUNT = 1_000_000_000;
    private static final int MAX_LOOP_CALLS = 10_000;
    private static final int RECONCILER_THREADS = 8;
    private static final long TIMEOUT_SECONDS = 60;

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
    PayoutRepository payoutRepository;

    @Autowired
    PlatformTransactionManager transactionManager;

    private final ExecutorService otherThreads = Executors.newCachedThreadPool();

    @AfterEach
    void stopOtherThreads() {
        otherThreads.shutdownNow();
    }

    @Test
    void aTimedOutPayoutTheBankSettledIsSettledByReconciliation() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmitTimeout(payout.id());
        bank.scriptStatus(payout.id(), BankPaymentStatus.SETTLED);
        drain();
        assertThat(payouts.get(payout.id()).status()).isEqualTo(PayoutStatus.PROCESSING);

        reconcile();

        assertThat(payouts.get(payout.id()).status()).isEqualTo(PayoutStatus.PROCESSING);
        assertThat(bank.statusCalls(payout.id())).isZero();

        clock.advance(RECONCILIATION_THRESHOLD);
        reconcile();

        Payout stored = payouts.get(payout.id());
        assertThat(stored.status()).isEqualTo(PayoutStatus.SETTLED);
        assertThat(stored.nextActionAt()).isNull();
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(700));
        assertThat(availableEntries(wallet)).hasSize(2);
        assertThat(bank.submitCalls(payout.id())).isEqualTo(1);
    }

    @Test
    void aTimedOutPayoutTheBankRejectedIsRefundedOnce() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmitTimeout(payout.id());
        bank.scriptStatus(payout.id(), BankPaymentStatus.REJECTED);
        drain();

        clock.advance(RECONCILIATION_THRESHOLD);
        reconcile();

        Payout stored = payouts.get(payout.id());
        assertThat(stored.status()).isEqualTo(PayoutStatus.FAILED);
        assertThat(stored.failureReason()).isEqualTo(PayoutFailureReason.REJECTED_BY_BANK);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(1000));
        assertThat(availableEntries(wallet)).hasSize(3);

        clock.advance(RECONCILIATION_THRESHOLD);
        reconcile();

        assertThat(payouts.get(payout.id())).isEqualTo(stored);
        assertThat(availableEntries(wallet)).hasSize(3);
        assertThat(bank.statusCalls(payout.id())).isEqualTo(1);
    }

    @Test
    void aPayoutClaimedButNeverSubmittedIsTriedAgain() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        claimWithoutCallingTheBank(payout, 0);
        bank.scriptStatus(payout.id(), BankPaymentStatus.NOT_FOUND);
        clock.advance(RECONCILIATION_THRESHOLD);
        Instant beforeReconciliation = clock.instant();

        reconcile();

        Payout waiting = payouts.get(payout.id());
        assertThat(waiting.status()).isEqualTo(PayoutStatus.REQUESTED);
        assertThat(waiting.attempts()).isEqualTo(1);
        assertThat(waiting.nextActionAt()).isBetween(beforeReconciliation.plus(BASE_DELAY),
                beforeReconciliation.plus(LONGEST_FIRST_BACKOFF));
        assertThat(bank.submitCalls(payout.id())).isZero();
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(700));

        clock.advance(LONGEST_FIRST_BACKOFF);
        drain();

        Payout settled = payouts.get(payout.id());
        assertThat(settled.status()).isEqualTo(PayoutStatus.SETTLED);
        assertThat(settled.attempts()).isEqualTo(2);
        assertThat(bank.submitCalls(payout.id())).isEqualTo(1);
    }

    @Test
    void notFoundOnTheLastAttemptFailsAndRefunds() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        claimWithoutCallingTheBank(payout, MAX_ATTEMPTS - 1);
        bank.scriptStatus(payout.id(), BankPaymentStatus.NOT_FOUND);
        clock.advance(RECONCILIATION_THRESHOLD);

        reconcile();

        Payout stored = payouts.get(payout.id());
        assertThat(stored.status()).isEqualTo(PayoutStatus.FAILED);
        assertThat(stored.failureReason()).isEqualTo(PayoutFailureReason.ATTEMPTS_EXHAUSTED);
        assertThat(stored.attempts()).isEqualTo(MAX_ATTEMPTS);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(1000));
        assertThat(bank.submitCalls(payout.id())).isZero();
    }

    @Test
    void aPendingPayoutStaysProcessingAndIsCheckedAgainLater() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmitTimeout(payout.id());
        bank.scriptStatus(payout.id(), BankPaymentStatus.PENDING);
        drain();
        Payout beforeTheCheck = payouts.get(payout.id());
        clock.advance(RECONCILIATION_THRESHOLD);
        Instant checkedAt = clock.instant();

        reconcile();

        Payout stored = payouts.get(payout.id());
        assertThat(stored.status()).isEqualTo(PayoutStatus.PROCESSING);
        assertThat(stored.nextActionAt()).isEqualTo(checkedAt.plus(RECONCILIATION_THRESHOLD));
        assertThat(stored.updatedAt()).isEqualTo(beforeTheCheck.updatedAt());
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(700));
        assertThat(bank.statusCalls(payout.id())).isEqualTo(1);

        reconcile();

        assertThat(bank.statusCalls(payout.id())).isEqualTo(1);
    }

    @Test
    void aPendingPayoutDoesNotBlockTheNextOne() {
        Wallet wallet = fundedWallet(1000);
        Payout pending = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmitTimeout(pending.id());
        bank.scriptStatus(pending.id(), BankPaymentStatus.PENDING);
        drain();
        clock.advance(Duration.ofMillis(1));
        Payout settled = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmitTimeout(settled.id());
        bank.scriptStatus(settled.id(), BankPaymentStatus.SETTLED);
        drain();
        clock.advance(RECONCILIATION_THRESHOLD);

        reconcile();

        assertThat(payouts.get(settled.id()).status()).isEqualTo(PayoutStatus.SETTLED);
        assertThat(payouts.get(pending.id()).status()).isEqualTo(PayoutStatus.PROCESSING);
        assertThat(bank.statusCalls(pending.id())).isEqualTo(1);
    }

    @Test
    void aStatusTimeoutChangesNothing() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmitTimeout(payout.id());
        bank.scriptStatusTimeout(payout.id());
        drain();
        clock.advance(RECONCILIATION_THRESHOLD);
        Instant checkedAt = clock.instant();

        reconcile();

        Payout stored = payouts.get(payout.id());
        assertThat(stored.status()).isEqualTo(PayoutStatus.PROCESSING);
        assertThat(stored.nextActionAt()).isEqualTo(checkedAt.plus(RECONCILIATION_THRESHOLD));
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(700));
        assertThat(bank.statusCalls(payout.id())).isEqualTo(1);

        clock.advance(RECONCILIATION_THRESHOLD.minusSeconds(1));
        reconcile();

        assertThat(bank.statusCalls(payout.id())).isEqualTo(1);

        clock.advance(Duration.ofSeconds(1));
        reconcile();

        assertThat(bank.statusCalls(payout.id())).isEqualTo(2);
        assertThat(payouts.get(payout.id()).status()).isEqualTo(PayoutStatus.PROCESSING);

        bank.scriptStatus(payout.id(), BankPaymentStatus.SETTLED);
        clock.advance(RECONCILIATION_THRESHOLD);
        reconcile();

        assertThat(payouts.get(payout.id()).status()).isEqualTo(PayoutStatus.SETTLED);
    }

    @Test
    void theBankStatusIsAskedWithNoTransactionOpen() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmitTimeout(payout.id());
        drain();
        clock.advance(RECONCILIATION_THRESHOLD);

        reconcile();

        assertThat(bank.transactionActiveDuringStatusCalls(payout.id())).containsExactly(false);
    }

    @Test
    void theReconcilerRefusesToRunInsideATransaction() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmitTimeout(payout.id());
        drain();
        clock.advance(RECONCILIATION_THRESHOLD);

        assertThatThrownBy(() -> new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> processor.reconcileOneStuckPayout()))
                .isInstanceOf(IllegalStateException.class);

        assertThat(bank.statusCalls(payout.id())).isZero();
    }

    @Test
    void aLateRejectionFromAttemptOneCannotUndoASettledPayout(CapturedOutput output) throws Exception {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        ScriptedBank.BlockedSubmit attemptOne = bank.scriptBlockedSubmit(payout.id());
        bank.scriptSubmits(payout.id(), BankSubmitOutcome.ACCEPTED);
        Future<?> lateWorker = otherThreads.submit(this::drain);
        attemptOne.awaitEntered();
        clock.advance(RECONCILIATION_THRESHOLD);
        bank.scriptStatus(payout.id(), BankPaymentStatus.NOT_FOUND);
        reconcile();
        assertThat(payouts.get(payout.id()).status()).isEqualTo(PayoutStatus.REQUESTED);
        clock.advance(LONGER_THAN_FIRST_BACKOFF);
        drain();
        Payout settled = payouts.get(payout.id());
        assertThat(settled.status()).isEqualTo(PayoutStatus.SETTLED);
        assertThat(settled.attempts()).isEqualTo(2);

        attemptOne.release(BankSubmitOutcome.REJECTED);
        lateWorker.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(payouts.get(payout.id())).isEqualTo(settled);
        assertThat(availableEntries(wallet)).hasSize(2)
                .noneMatch(entry -> "PAYOUT_REFUND".equals(entry.get("type")));
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(700));
        assertThat(errorLinesAbout(payout.id(), output)).isEmpty();
    }

    @Test
    void aLateRejectionFromAttemptOneCannotTouchAttemptTwoInFlight() throws Exception {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        ScriptedBank.BlockedSubmit attemptOne = bank.scriptBlockedSubmit(payout.id());
        ScriptedBank.BlockedSubmit attemptTwo = bank.scriptBlockedSubmit(payout.id());
        Future<?> firstWorker = otherThreads.submit(this::drain);
        attemptOne.awaitEntered();
        clock.advance(RECONCILIATION_THRESHOLD);
        bank.scriptStatus(payout.id(), BankPaymentStatus.NOT_FOUND);
        reconcile();
        clock.advance(LONGER_THAN_FIRST_BACKOFF);
        Future<?> secondWorker = otherThreads.submit(this::drain);
        attemptTwo.awaitEntered();

        attemptOne.release(BankSubmitOutcome.REJECTED);
        firstWorker.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        Payout inFlight = payouts.get(payout.id());
        assertThat(inFlight.status()).isEqualTo(PayoutStatus.PROCESSING);
        assertThat(inFlight.attempts()).isEqualTo(2);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(700));
        assertThat(availableEntries(wallet)).hasSize(2);

        attemptTwo.release(BankSubmitOutcome.ACCEPTED);
        secondWorker.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(payouts.get(payout.id()).status()).isEqualTo(PayoutStatus.SETTLED);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(700));
        assertThat(availableEntries(wallet)).hasSize(2);
    }

    @Test
    void aLateRejectionCannotUndoWhatReconciliationSettled(CapturedOutput output) throws Exception {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        ScriptedBank.BlockedSubmit attemptOne = bank.scriptBlockedSubmit(payout.id());
        Future<?> lateWorker = otherThreads.submit(this::drain);
        attemptOne.awaitEntered();
        clock.advance(RECONCILIATION_THRESHOLD);
        bank.scriptStatus(payout.id(), BankPaymentStatus.SETTLED);
        reconcile();
        Payout settled = payouts.get(payout.id());
        assertThat(settled.status()).isEqualTo(PayoutStatus.SETTLED);
        assertThat(settled.attempts()).isEqualTo(1);

        attemptOne.release(BankSubmitOutcome.REJECTED);
        lateWorker.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(payouts.get(payout.id())).isEqualTo(settled);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(700));
        assertThat(availableEntries(wallet)).hasSize(2)
                .noneMatch(entry -> "PAYOUT_REFUND".equals(entry.get("type")));
        assertThat(errorLinesAbout(payout.id(), output)).isEmpty();
    }

    @Test
    void aLatePaidAnswerSettlesAPayoutWaitingForItsNextAttempt(CapturedOutput output) throws Exception {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        ScriptedBank.BlockedSubmit attemptOne = bank.scriptBlockedSubmit(payout.id());
        Future<?> lateWorker = otherThreads.submit(this::drain);
        attemptOne.awaitEntered();
        clock.advance(RECONCILIATION_THRESHOLD);
        bank.scriptStatus(payout.id(), BankPaymentStatus.NOT_FOUND);
        reconcile();
        assertThat(payouts.get(payout.id()).status()).isEqualTo(PayoutStatus.REQUESTED);

        attemptOne.release(BankSubmitOutcome.ACCEPTED);
        lateWorker.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        Payout settled = payouts.get(payout.id());
        assertThat(settled.status()).isEqualTo(PayoutStatus.SETTLED);
        assertThat(settled.attempts()).isEqualTo(1);
        assertThat(settled.nextActionAt()).isNull();

        clock.advance(LONGER_THAN_FIRST_BACKOFF);
        drain();

        assertThat(payouts.get(payout.id())).isEqualTo(settled);
        assertThat(bank.submitCalls(payout.id())).isEqualTo(1);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(700));
        assertThat(availableEntries(wallet)).hasSize(2);
        assertThat(errorLinesAbout(payout.id(), output)).isEmpty();
    }

    @Test
    void aLatePaidAnswerSettlesAPayoutWhoseNextAttemptIsInFlight() throws Exception {
        long amount = ThreadLocalRandom.current().nextLong(SMALLEST_UNIQUE_AMOUNT, LARGEST_UNIQUE_AMOUNT);
        Wallet wallet = fundedWallet(amount);
        Payout payout = payouts.request(wallet.id(), sar(amount), DESTINATION);
        ScriptedBank.BlockedSubmit attemptOne = bank.scriptBlockedSubmit(payout.id());
        ScriptedBank.BlockedSubmit attemptTwo = bank.scriptBlockedSubmit(payout.id());
        Future<?> firstWorker = otherThreads.submit(this::drain);
        attemptOne.awaitEntered();
        clock.advance(RECONCILIATION_THRESHOLD);
        bank.scriptStatus(payout.id(), BankPaymentStatus.NOT_FOUND);
        reconcile();
        clock.advance(LONGER_THAN_FIRST_BACKOFF);
        Future<?> secondWorker = otherThreads.submit(this::drain);
        attemptTwo.awaitEntered();

        attemptOne.release(BankSubmitOutcome.ACCEPTED);
        firstWorker.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        Payout settled = payouts.get(payout.id());
        assertThat(settled.status()).isEqualTo(PayoutStatus.SETTLED);
        assertThat(settled.attempts()).isEqualTo(2);

        attemptTwo.release(BankSubmitOutcome.ACCEPTED);
        secondWorker.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(payouts.get(payout.id())).isEqualTo(settled);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(0));
        assertThat(availableEntries(wallet)).hasSize(2);
        assertThat(jdbc.sql("""
                select count(*) from ledger_entry e join ledger_transaction t on t.id = e.transaction_id
                where t.type = 'PAYOUT_SETTLEMENT' and e.amount = ?""")
                .param(amount).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void twoReconcilersCheckOnePayoutOnce() throws Exception {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmitTimeout(payout.id());
        drain();
        clock.advance(RECONCILIATION_THRESHOLD);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> done = new ArrayList<>();
        for (int i = 0; i < RECONCILER_THREADS; i++) {
            done.add(otherThreads.submit(() -> {
                assertThat(start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
                reconcile();
                return null;
            }));
        }
        start.countDown();
        for (Future<?> future : done) {
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }

        assertThat(bank.statusCalls(payout.id())).isEqualTo(1);
    }

    @Test
    void aStatusTimeoutDoesNotStopReconciliationFromTakingTheNextPayout() {
        Wallet wallet = fundedWallet(1000);
        Payout timingOut = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmitTimeout(timingOut.id());
        bank.scriptStatusTimeout(timingOut.id());
        drain();
        clock.advance(Duration.ofMillis(1));
        Payout settling = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmitTimeout(settling.id());
        bank.scriptStatus(settling.id(), BankPaymentStatus.SETTLED);
        drain();
        clock.advance(RECONCILIATION_THRESHOLD);

        reconcile();

        assertThat(payouts.get(settling.id()).status()).isEqualTo(PayoutStatus.SETTLED);
        assertThat(payouts.get(timingOut.id()).status()).isEqualTo(PayoutStatus.PROCESSING);
        assertThat(bank.statusCalls(timingOut.id())).isEqualTo(1);

        bank.scriptStatus(timingOut.id(), BankPaymentStatus.SETTLED);
        clock.advance(RECONCILIATION_THRESHOLD);
        reconcile();

        assertThat(payouts.get(timingOut.id()).status()).isEqualTo(PayoutStatus.SETTLED);
    }

    @Test
    void aPaidAnswerForAPayoutAlreadyRefundedIsReportedAsAnError(CapturedOutput output) throws Exception {
        long amount = ThreadLocalRandom.current().nextLong(SMALLEST_UNIQUE_AMOUNT, LARGEST_UNIQUE_AMOUNT);
        Wallet wallet = fundedWallet(amount);
        Payout payout = payouts.request(wallet.id(), sar(amount), DESTINATION);
        requeueAfterAttempts(payout, MAX_ATTEMPTS - 1);
        ScriptedBank.BlockedSubmit lastAttempt = bank.scriptBlockedSubmit(payout.id());
        Future<?> lateWorker = otherThreads.submit(this::drain);
        lastAttempt.awaitEntered();
        clock.advance(RECONCILIATION_THRESHOLD);
        bank.scriptStatus(payout.id(), BankPaymentStatus.NOT_FOUND);
        reconcile();
        Payout refunded = payouts.get(payout.id());
        assertThat(refunded.status()).isEqualTo(PayoutStatus.FAILED);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(amount));
        assertThat(errorLinesAbout(payout.id(), output)).isEmpty();

        lastAttempt.release(BankSubmitOutcome.ACCEPTED);
        lateWorker.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(payouts.get(payout.id())).isEqualTo(refunded);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(amount));
        assertThat(jdbc.sql("""
                select count(*) from ledger_entry e join ledger_transaction t on t.id = e.transaction_id
                where t.type = 'PAYOUT_SETTLEMENT' and e.amount = ?""")
                .param(amount).query(Long.class).single()).isZero();
        assertThat(errorLinesAbout(payout.id(), output)).singleElement().asString()
                .contains("(" + amount + " minor units SAR, attempt " + MAX_ATTEMPTS + ")");
    }

    @Test
    void aDroppedPaidAnswerForAReversedPayoutIsNotAnError(CapturedOutput output) throws Exception {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        ScriptedBank.BlockedSubmit attemptOne = bank.scriptBlockedSubmit(payout.id());
        bank.scriptSubmits(payout.id(), BankSubmitOutcome.ACCEPTED);
        Future<?> lateWorker = otherThreads.submit(this::drain);
        attemptOne.awaitEntered();
        clock.advance(RECONCILIATION_THRESHOLD);
        bank.scriptStatus(payout.id(), BankPaymentStatus.NOT_FOUND);
        reconcile();
        clock.advance(LONGER_THAN_FIRST_BACKOFF);
        drain();
        payouts.reverse(payout.id());

        attemptOne.release(BankSubmitOutcome.ACCEPTED);
        lateWorker.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(payouts.get(payout.id()).status()).isEqualTo(PayoutStatus.REVERSED);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(1000));
        assertThat(errorLinesAbout(payout.id(), output)).isEmpty();
    }

    @Test
    void aDroppedRejectionForAFailedPayoutIsNotAnError(CapturedOutput output) throws Exception {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        requeueAfterAttempts(payout, MAX_ATTEMPTS - 1);
        ScriptedBank.BlockedSubmit lastAttempt = bank.scriptBlockedSubmit(payout.id());
        Future<?> lateWorker = otherThreads.submit(this::drain);
        lastAttempt.awaitEntered();
        clock.advance(RECONCILIATION_THRESHOLD);
        bank.scriptStatus(payout.id(), BankPaymentStatus.NOT_FOUND);
        reconcile();
        Payout refunded = payouts.get(payout.id());
        assertThat(refunded.status()).isEqualTo(PayoutStatus.FAILED);

        lastAttempt.release(BankSubmitOutcome.REJECTED);
        lateWorker.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(payouts.get(payout.id())).isEqualTo(refunded);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(1000));
        assertThat(errorLinesAbout(payout.id(), output)).isEmpty();
    }

    private List<String> errorLinesAbout(UUID payoutId, CapturedOutput output) {
        return output.getOut().lines()
                .filter(line -> line.contains(payoutId.toString()) && line.contains("\"level\":\"ERROR\"")).toList();
    }

    private void requeueAfterAttempts(Payout payout, int attemptsAlreadyMade) {
        store(afterAttempts(payout, attemptsAlreadyMade));
    }

    private void claimWithoutCallingTheBank(Payout payout, int attemptsAlreadyMade) {
        Instant now = clock.instant();
        store(afterAttempts(payout, attemptsAlreadyMade).claim(now, now.plus(RECONCILIATION_THRESHOLD)));
    }

    private Payout afterAttempts(Payout payout, int attemptsAlreadyMade) {
        Instant now = clock.instant();
        Payout requeued = payout;
        for (int attempt = 0; attempt < attemptsAlreadyMade; attempt++) {
            requeued = requeued.claim(now, now.plus(RECONCILIATION_THRESHOLD)).retryAt(now, now);
        }
        return requeued;
    }

    private void store(Payout payout) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> payoutRepository.update(payout));
    }

    private void drain() {
        int calls = 0;
        while (processor.processOneDuePayout()) {
            assertThat(++calls).as("calls to the worker").isLessThanOrEqualTo(MAX_LOOP_CALLS);
        }
    }

    private void reconcile() {
        int calls = 0;
        while (processor.reconcileOneStuckPayout()) {
            assertThat(++calls).as("calls to the reconciler").isLessThanOrEqualTo(MAX_LOOP_CALLS);
        }
    }

    private List<Map<String, Object>> availableEntries(Wallet wallet) {
        return jdbc.sql("""
                select e.amount, t.type from ledger_entry e join ledger_transaction t on t.id = e.transaction_id
                where e.account_id = ? order by e.id""")
                .param(wallet.availableAccountId()).query().listOfRows();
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
