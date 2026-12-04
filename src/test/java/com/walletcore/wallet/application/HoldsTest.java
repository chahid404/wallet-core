package com.walletcore.wallet.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.walletcore.TestClock;
import com.walletcore.TestPostgres;
import com.walletcore.ledger.domain.InsufficientFundsException;
import com.walletcore.ledger.domain.Money;
import com.walletcore.wallet.domain.CaptureExceedsHoldException;
import com.walletcore.wallet.domain.CurrencyMismatchException;
import com.walletcore.wallet.domain.Hold;
import com.walletcore.wallet.domain.HoldNotFoundException;
import com.walletcore.wallet.domain.HoldStateConflictException;
import com.walletcore.wallet.domain.HoldStatus;
import com.walletcore.wallet.domain.Wallet;
import com.walletcore.wallet.domain.WalletNotFoundException;

@SpringBootTest
@Import(TestPostgres.Config.class)
class HoldsTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final Currency USD = Currency.getInstance("USD");
    private static final long TIMEOUT_SECONDS = 60;
    private static final int RACE_ROUNDS = 50;
    private static final int READ_ROUNDS = 200;
    private static final int DEADLOCK_THREADS = 4;
    private static final int DEADLOCK_ROUNDS = 50;

    @Autowired
    Holds holds;

    @Autowired
    Wallets wallets;

    @Autowired
    TestClock clock;

    @Autowired
    JdbcClient jdbc;

    @Test
    void authorizeMovesMoneyFromAvailableToHeld() {
        Wallet wallet = fundedWallet(1000);

        Hold hold = holds.authorize(wallet.id(), sar(300));

        assertBalances(wallet, 700, 300);
        assertThat(hold.status()).isEqualTo(HoldStatus.AUTHORIZED);
        assertThat(hold.expiresAt()).isEqualTo(clock.instant().plus(Duration.ofDays(7)));
        assertThat(holds.get(hold.id())).isEqualTo(hold);
        assertThat(entryAmounts(transactionOf("HOLD_AUTHORIZE", wallet.heldAccountId()), wallet.heldAccountId()))
                .containsExactly(300L);
    }

    @Test
    void authorizeWithoutEnoughFundsLeavesNoHold() {
        Wallet wallet = fundedWallet(100);

        assertThatThrownBy(() -> holds.authorize(wallet.id(), sar(101)))
                .isInstanceOf(InsufficientFundsException.class);

        assertThat(jdbc.sql("select count(*) from hold where wallet_id = ?")
                .param(wallet.id()).query(Long.class).single()).isZero();
        assertBalances(wallet, 100, 0);
    }

    @Test
    void fullCaptureSendsEverythingToCardSettlement() {
        Wallet wallet = fundedWallet(1000);
        Hold hold = holds.authorize(wallet.id(), sar(300));

        Hold captured = holds.capture(hold.id(), sar(300));

        assertBalances(wallet, 700, 0);
        assertThat(holds.get(hold.id())).isEqualTo(captured);
        UUID transactionId = transactionOf("HOLD_CAPTURE", wallet.heldAccountId());
        assertThat(entryCount(transactionId)).isEqualTo(2);
        assertThat(entryAmounts(transactionId, cardSettlementAccount())).containsExactly(300L);
    }

    @Test
    void partialCaptureReturnsTheRemainder() {
        Wallet wallet = fundedWallet(1000);
        Hold hold = holds.authorize(wallet.id(), sar(300));

        Hold captured = holds.capture(hold.id(), sar(120));

        assertBalances(wallet, 880, 0);
        UUID transactionId = transactionOf("HOLD_CAPTURE", wallet.heldAccountId());
        assertThat(entryCount(transactionId)).isEqualTo(3);
        assertThat(entryAmounts(transactionId, cardSettlementAccount())).containsExactly(120L);
        assertThat(captured.status()).isEqualTo(HoldStatus.CAPTURED);
        assertThat(captured.capturedAmount()).isEqualTo(sar(120));
        assertThat(holds.get(hold.id())).isEqualTo(captured);
    }

    @Test
    void heldMoneyCannotBeSpent() {
        Wallet wallet = fundedWallet(1000);
        Wallet other = wallets.create("other", SAR).wallet();
        Hold hold = holds.authorize(wallet.id(), sar(800));

        assertThatThrownBy(() -> wallets.transfer(wallet.id(), other.id(), sar(300)))
                .isInstanceOf(InsufficientFundsException.class);

        assertBalances(wallet, 200, 800);
        assertBalances(other, 0, 0);
        holds.release(hold.id());
        wallets.transfer(wallet.id(), other.id(), sar(300));
        assertBalances(wallet, 700, 0);
        assertBalances(other, 300, 0);
    }

    @Test
    void releaseReturnsTheFullAmount() {
        Wallet wallet = fundedWallet(1000);
        Hold hold = holds.authorize(wallet.id(), sar(300));

        Hold released = holds.release(hold.id());

        assertBalances(wallet, 1000, 0);
        assertThat(released.status()).isEqualTo(HoldStatus.RELEASED);
        assertThat(holds.get(hold.id())).isEqualTo(released);
        assertThat(entryAmounts(transactionOf("HOLD_RELEASE", wallet.heldAccountId()), wallet.heldAccountId()))
                .containsExactly(-300L);
    }

    @Test
    void captureAndReleaseStoreTheLaterUpdatedAtAndKeepCreatedAt() {
        Wallet wallet = fundedWallet(1000);
        Hold toCapture = holds.authorize(wallet.id(), sar(300));
        Hold toRelease = holds.authorize(wallet.id(), sar(300));
        clock.advance(Duration.ofMinutes(1));

        holds.capture(toCapture.id(), sar(100));
        holds.release(toRelease.id());

        Hold captured = holds.get(toCapture.id());
        Hold released = holds.get(toRelease.id());
        assertThat(captured.updatedAt()).isEqualTo(clock.instant()).isAfter(toCapture.createdAt());
        assertThat(captured.createdAt()).isEqualTo(toCapture.createdAt());
        assertThat(released.updatedAt()).isEqualTo(clock.instant()).isAfter(toRelease.createdAt());
        assertThat(released.createdAt()).isEqualTo(toRelease.createdAt());
    }

    @Test
    void captureAfterExpiryChangesNothing() {
        Wallet wallet = fundedWallet(1000);
        Hold hold = holds.authorize(wallet.id(), sar(300));
        clock.advance(Duration.ofDays(7));

        assertThatThrownBy(() -> holds.capture(hold.id(), sar(300)))
                .isInstanceOf(HoldStateConflictException.class);

        assertBalances(wallet, 700, 300);
        assertThat(holds.get(hold.id()).status()).isEqualTo(HoldStatus.AUTHORIZED);
    }

    @Test
    void captureTwiceIsAConflict() {
        Wallet wallet = fundedWallet(1000);
        Hold hold = holds.authorize(wallet.id(), sar(300));
        holds.capture(hold.id(), sar(300));

        assertThatThrownBy(() -> holds.capture(hold.id(), sar(300)))
                .isInstanceOf(HoldStateConflictException.class);

        assertBalances(wallet, 700, 0);
    }

    @Test
    void releaseAfterCaptureIsAConflict() {
        Wallet wallet = fundedWallet(1000);
        Hold hold = holds.authorize(wallet.id(), sar(300));
        holds.capture(hold.id(), sar(300));

        assertThatThrownBy(() -> holds.release(hold.id()))
                .isInstanceOfSatisfying(HoldStateConflictException.class,
                        e -> assertThat(e.status()).isEqualTo(HoldStatus.CAPTURED));

        assertBalances(wallet, 700, 0);
    }

    @Test
    void captureAboveTheHoldIsRejected() {
        Wallet wallet = fundedWallet(1000);
        Hold hold = holds.authorize(wallet.id(), sar(300));

        assertThatThrownBy(() -> holds.capture(hold.id(), sar(301)))
                .isInstanceOf(CaptureExceedsHoldException.class);

        assertBalances(wallet, 700, 300);
        assertThat(holds.get(hold.id()).status()).isEqualTo(HoldStatus.AUTHORIZED);
    }

    @Test
    void captureInAnotherCurrencyIsRejected() {
        Wallet wallet = fundedWallet(1000);
        Hold hold = holds.authorize(wallet.id(), sar(300));

        assertThatThrownBy(() -> holds.capture(hold.id(), new Money(300, USD)))
                .isInstanceOf(CurrencyMismatchException.class);

        assertBalances(wallet, 700, 300);
    }

    @Test
    void authorizeInAnotherCurrencyIsRejected() {
        Wallet wallet = fundedWallet(1000);

        assertThatThrownBy(() -> holds.authorize(wallet.id(), new Money(300, USD)))
                .isInstanceOf(CurrencyMismatchException.class);

        assertBalances(wallet, 1000, 0);
    }

    @Test
    void unknownHoldIsNotFound() {
        UUID unknown = UUID.randomUUID();

        assertThatThrownBy(() -> holds.get(unknown)).isInstanceOfSatisfying(HoldNotFoundException.class,
                e -> assertThat(e.holdId()).isEqualTo(unknown));
        assertThatThrownBy(() -> holds.capture(unknown, sar(10))).isInstanceOf(HoldNotFoundException.class);
        assertThatThrownBy(() -> holds.release(unknown)).isInstanceOf(HoldNotFoundException.class);
    }

    @Test
    void authorizeOnUnknownWalletIsNotFound() {
        UUID unknown = UUID.randomUUID();

        assertThatThrownBy(() -> holds.authorize(unknown, sar(10)))
                .isInstanceOfSatisfying(WalletNotFoundException.class,
                        e -> assertThat(e.walletId()).isEqualTo(unknown));
    }

    @Test
    void captureAndReleaseAtTheSameTimeMoveTheMoneyOnce() throws Exception {
        long bystanderAmount = 100;
        Wallet wallet = fundedWallet(RACE_ROUNDS * 100L + bystanderAmount);
        holds.authorize(wallet.id(), sar(bystanderAmount));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int captureWins = 0;
        try {
            for (int round = 0; round < RACE_ROUNDS; round++) {
                UUID holdId = holds.authorize(wallet.id(), sar(100)).id();
                CountDownLatch start = new CountDownLatch(1);
                Future<Throwable> capture = pool.submit(() -> attempt(start, () -> holds.capture(holdId, sar(100))));
                Future<Throwable> release = pool.submit(() -> attempt(start, () -> holds.release(holdId)));
                start.countDown();
                Throwable captureFailure = capture.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                Throwable releaseFailure = release.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

                boolean captureWon = captureFailure == null;
                assertThat(captureWon ^ releaseFailure == null)
                        .as("round %d: exactly one call succeeds, got capture=%s release=%s",
                                round, captureFailure, releaseFailure)
                        .isTrue();
                assertThat(captureWon ? releaseFailure : captureFailure)
                        .as("round %d: the loser", round).isInstanceOf(HoldStateConflictException.class);
                assertThat(wallets.get(wallet.id()).held()).as("round %d: held", round).isEqualTo(sar(bystanderAmount));
                assertThat(holds.get(holdId).status())
                        .isEqualTo(captureWon ? HoldStatus.CAPTURED : HoldStatus.RELEASED);
                if (captureWon) {
                    captureWins++;
                }
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(RACE_ROUNDS * 100L - captureWins * 100L));
    }

    @Test
    void parallelHoldOperationsOnOneWalletNeverDeadlock() throws Exception {
        long openingBalance = 10_000;
        Wallet wallet = fundedWallet(openingBalance);
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        AtomicInteger completedOperations = new AtomicInteger();
        AtomicLong capturedTotal = new AtomicLong();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(DEADLOCK_THREADS);
        try {
            List<Future<?>> done = new ArrayList<>();
            for (int thread = 0; thread < DEADLOCK_THREADS; thread++) {
                done.add(pool.submit(() -> record(failures, start, () -> {
                    for (int i = 0; i < DEADLOCK_ROUNDS; i++) {
                        UUID holdId = holds.authorize(wallet.id(), sar(10)).id();
                        if (i % 2 == 0) {
                            holds.capture(holdId, sar(7));
                            capturedTotal.addAndGet(7);
                        } else {
                            holds.release(holdId);
                        }
                        completedOperations.addAndGet(2);
                    }
                })));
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
        assertThat(completedOperations).hasValue(DEADLOCK_THREADS * DEADLOCK_ROUNDS * 2);
        assertBalances(wallet, openingBalance - capturedTotal.get(), 0);
        assertThat(capturedTotal).hasValue(DEADLOCK_THREADS * (DEADLOCK_ROUNDS / 2) * 7L);
    }

    @Test
    void getShowsBothBalancesFromOneConsistentRead() throws Exception {
        Wallet wallet = fundedWallet(1000);
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        AtomicInteger readsWithAHoldInFlight = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> done = new ArrayList<>();
            done.add(pool.submit(() -> record(failures, start, () -> {
                for (int i = 0; i < READ_ROUNDS; i++) {
                    UUID holdId = holds.authorize(wallet.id(), sar(100)).id();
                    holds.release(holdId);
                }
            })));
            done.add(pool.submit(() -> record(failures, start, () -> {
                for (int i = 0; i < READ_ROUNDS; i++) {
                    WalletBalances balances = wallets.get(wallet.id());
                    long total = balances.available().minorUnits() + balances.held().minorUnits();
                    if (total != 1000) {
                        throw new AssertionError("available + held was " + total + " in read " + i);
                    }
                    if (balances.held().minorUnits() == 100) {
                        readsWithAHoldInFlight.incrementAndGet();
                    }
                }
            })));
            start.countDown();
            for (Future<?> future : done) {
                future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(failures).as("failures: %s", failures).isEmpty();
        assertThat(readsWithAHoldInFlight.get()).as("reads that overlapped a hold").isPositive();
    }

    private static Throwable attempt(CountDownLatch start, Runnable action) {
        try {
            if (!start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                return new IllegalStateException("start signal not received");
            }
            action.run();
            return null;
        } catch (Throwable t) {
            return t;
        }
    }

    private static void record(List<Throwable> failures, CountDownLatch start, Runnable body) {
        Throwable failure = attempt(start, body);
        if (failure != null) {
            failures.add(failure);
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

    private void assertBalances(Wallet wallet, long available, long held) {
        WalletBalances balances = wallets.get(wallet.id());
        assertThat(balances.available()).isEqualTo(sar(available));
        assertThat(balances.held()).isEqualTo(sar(held));
    }

    private UUID transactionOf(String type, UUID accountId) {
        return jdbc.sql("""
                select t.id from ledger_transaction t join ledger_entry e on e.transaction_id = t.id
                where t.type = ? and e.account_id = ?""")
                .params(type, accountId).query(UUID.class).single();
    }

    private long entryCount(UUID transactionId) {
        return jdbc.sql("select count(*) from ledger_entry where transaction_id = ?")
                .param(transactionId).query(Long.class).single();
    }

    private List<Long> entryAmounts(UUID transactionId, UUID accountId) {
        return jdbc.sql("select amount from ledger_entry where transaction_id = ? and account_id = ?")
                .params(transactionId, accountId).query(Long.class).list();
    }

    private UUID cardSettlementAccount() {
        return jdbc.sql("select id from account where system_code = 'CARD_SETTLEMENT' and currency = 'SAR'")
                .query(UUID.class).single();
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
