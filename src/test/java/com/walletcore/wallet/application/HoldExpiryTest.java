package com.walletcore.wallet.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.ZoneOffset;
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

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.walletcore.TestClock;
import com.walletcore.TestPostgres;
import com.walletcore.ledger.domain.Money;
import com.walletcore.wallet.domain.Hold;
import com.walletcore.wallet.domain.HoldStatus;
import com.walletcore.wallet.domain.Wallet;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

@SpringBootTest
@Import(TestPostgres.Config.class)
class HoldExpiryTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final Duration TTL = Duration.ofDays(7);
    private static final long TIMEOUT_SECONDS = 60;
    private static final long LOCKED_LOOP_TIMEOUT_SECONDS = 20;
    private static final int MAX_EXPIRY_CALLS = 1_000;
    private static final int HOLDS_PER_WALLET = 100;
    private static final int TRANSFER_THREADS_PER_DIRECTION = 4;
    private static final int TRANSFERS_PER_THREAD = 50;
    private static final int AUTHORIZE_THREADS_PER_WALLET = 3;
    private static final int EXPIRY_THREADS = 2;
    private static final long FORWARD_AMOUNT = 3;
    private static final long BACKWARD_AMOUNT = 2;
    private static final long HOLD_AMOUNT = 10;
    private static final long OPENING_BALANCE = 10_000;

    @Autowired
    Holds holds;

    @Autowired
    Wallets wallets;

    @Autowired
    TestClock clock;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ApplicationContext context;

    @Test
    void aDueHoldIsExpiredAndItsMoneyReturns() {
        Wallet wallet = fundedWallet(1000);
        Hold hold = holds.authorize(wallet.id(), sar(300));
        clock.advance(TTL);

        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        new HoldExpiry(holds, meters).expireDueHolds();

        assertThat(meters.get("holds.expired").counter().count()).isGreaterThanOrEqualTo(1);
        assertThat(holds.get(hold.id()).status()).isEqualTo(HoldStatus.EXPIRED);
        assertThat(holds.get(hold.id()).updatedAt()).isEqualTo(clock.instant());
        assertBalances(wallet, 1000, 0);
        assertThat(jdbc.sql("""
                select count(*) from ledger_transaction t join ledger_entry e on e.transaction_id = t.id
                where t.type = 'HOLD_EXPIRY' and e.account_id = ?""")
                .param(wallet.heldAccountId()).query(Long.class).single()).isOne();
    }

    @Test
    void theExpiredCounterEqualsTheHoldsExpiredByTheRun() {
        Wallet wallet = fundedWallet(1000);
        holds.authorize(wallet.id(), sar(100));
        holds.authorize(wallet.id(), sar(200));
        clock.advance(TTL);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();

        new HoldExpiry(holds, meters).expireDueHolds();

        long expiredByThisRun = jdbc.sql("select count(*) from hold where status = 'EXPIRED' and updated_at = ?")
                .param(clock.instant().atOffset(ZoneOffset.UTC)).query(Long.class).single();
        assertThat(expiredByThisRun).isGreaterThanOrEqualTo(2);
        assertThat(meters.get("holds.expired").counter().count()).isEqualTo((double) expiredByThisRun);
    }

    @Test
    void theOldestDueHoldIsExpiredFirst() {
        Wallet wallet = fundedWallet(1000);
        Hold earlier = holds.authorize(wallet.id(), sar(100));
        clock.advance(Duration.ofMillis(1));
        Hold later = holds.authorize(wallet.id(), sar(200));
        clock.advance(TTL);

        int calls = 0;
        while (holds.get(later.id()).status() != HoldStatus.EXPIRED) {
            assertThat(++calls).as("calls to expire the later hold").isLessThanOrEqualTo(MAX_EXPIRY_CALLS);
            holds.expireOneDueHold();
            if (holds.get(later.id()).status() == HoldStatus.EXPIRED) {
                assertThat(holds.get(earlier.id()).status()).isEqualTo(HoldStatus.EXPIRED);
            }
        }
    }

    @Test
    void aHoldThatIsNotDueIsLeftAlone() {
        Wallet wallet = fundedWallet(1000);
        Hold hold = holds.authorize(wallet.id(), sar(300));

        newExpiry().expireDueHolds();

        assertThat(holds.get(hold.id()).status()).isEqualTo(HoldStatus.AUTHORIZED);
        assertBalances(wallet, 700, 300);
    }

    @Test
    void aCapturedHoldIsNeverExpired() {
        Wallet wallet = fundedWallet(1000);
        Hold hold = holds.authorize(wallet.id(), sar(300));
        holds.capture(hold.id(), sar(300));
        clock.advance(TTL);

        newExpiry().expireDueHolds();

        assertThat(holds.get(hold.id()).status()).isEqualTo(HoldStatus.CAPTURED);
        assertBalances(wallet, 700, 0);
    }

    @Test
    void theLoopSkipsAHoldLockedByAnotherTransaction() throws Exception {
        Wallet lockedWallet = fundedWallet(1000);
        Wallet freeWallet = fundedWallet(1000);
        Hold locked = holds.authorize(lockedWallet.id(), sar(300));
        clock.advance(Duration.ofMillis(1));
        Hold free = holds.authorize(freeWallet.id(), sar(300));
        clock.advance(TTL);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (Connection holder = TestPostgres.dataSource().getConnection()) {
            holder.setAutoCommit(false);
            lockHoldRow(holder, locked.id());

            Future<?> loop = worker.submit(() -> newExpiry().expireDueHolds());
            loop.get(LOCKED_LOOP_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            assertThat(holds.get(free.id()).status()).isEqualTo(HoldStatus.EXPIRED);
            assertThat(holds.get(locked.id()).status()).isEqualTo(HoldStatus.AUTHORIZED);
            holder.rollback();

            worker.submit(() -> newExpiry().expireDueHolds()).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

            assertThat(holds.get(locked.id()).status()).isEqualTo(HoldStatus.EXPIRED);
            assertBalances(lockedWallet, 1000, 0);
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void theScheduledJobIsOffInTests() {
        assertThat(context.getBeanNamesForType(HoldExpiry.class)).isEmpty();
    }

    @Test
    void expiryRunsAgainstParallelTransfersWithoutDeadlock() throws Exception {
        Wallet walletA = fundedWallet(OPENING_BALANCE);
        Wallet walletB = fundedWallet(OPENING_BALANCE);
        List<UUID> holdIds = new ArrayList<>();
        for (int i = 0; i < HOLDS_PER_WALLET; i++) {
            holdIds.add(holds.authorize(walletA.id(), sar(HOLD_AMOUNT)).id());
            holdIds.add(holds.authorize(walletB.id(), sar(HOLD_AMOUNT)).id());
        }
        clock.advance(TTL);
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        AtomicInteger completedTransfers = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2 * TRANSFER_THREADS_PER_DIRECTION + EXPIRY_THREADS);
        try {
            List<Future<?>> done = new ArrayList<>();
            for (int i = 0; i < TRANSFER_THREADS_PER_DIRECTION; i++) {
                done.add(pool.submit(() -> record(failures, start, () -> repeatTransfers(
                        completedTransfers, walletA, walletB, FORWARD_AMOUNT))));
                done.add(pool.submit(() -> record(failures, start, () -> repeatTransfers(
                        completedTransfers, walletB, walletA, BACKWARD_AMOUNT))));
            }
            for (int i = 0; i < EXPIRY_THREADS; i++) {
                done.add(pool.submit(() -> record(failures, start, () -> newExpiry().expireDueHolds())));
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
        assertThat(holdIds).allSatisfy(id -> assertThat(holds.get(id).status()).isEqualTo(HoldStatus.EXPIRED));
        long netForwardFlow = transfersPerDirection * (FORWARD_AMOUNT - BACKWARD_AMOUNT);
        assertBalances(walletA, OPENING_BALANCE - netForwardFlow, 0);
        assertBalances(walletB, OPENING_BALANCE + netForwardFlow, 0);
    }

    @Test
    void expiryRunsAgainstParallelAuthorizeAndReleaseWithoutDeadlock() throws Exception {
        Wallet walletA = fundedWallet(OPENING_BALANCE);
        Wallet walletB = fundedWallet(OPENING_BALANCE);
        for (int i = 0; i < HOLDS_PER_WALLET; i++) {
            holds.authorize(walletA.id(), sar(HOLD_AMOUNT));
            holds.authorize(walletB.id(), sar(HOLD_AMOUNT));
        }
        clock.advance(TTL);
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2 * AUTHORIZE_THREADS_PER_WALLET + EXPIRY_THREADS);
        try {
            List<Future<?>> done = new ArrayList<>();
            for (int i = 0; i < AUTHORIZE_THREADS_PER_WALLET; i++) {
                done.add(pool.submit(() -> record(failures, start, () -> repeatAuthorizeAndRelease(walletA))));
                done.add(pool.submit(() -> record(failures, start, () -> repeatAuthorizeAndRelease(walletB))));
            }
            for (int i = 0; i < EXPIRY_THREADS; i++) {
                done.add(pool.submit(() -> record(failures, start, () -> newExpiry().expireDueHolds())));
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
        assertBalances(walletA, OPENING_BALANCE, 0);
        assertBalances(walletB, OPENING_BALANCE, 0);
    }

    private HoldExpiry newExpiry() {
        return new HoldExpiry(holds, new SimpleMeterRegistry());
    }

    private void repeatAuthorizeAndRelease(Wallet wallet) {
        for (int i = 0; i < TRANSFERS_PER_THREAD; i++) {
            holds.release(holds.authorize(wallet.id(), sar(5)).id());
        }
    }

    private void repeatTransfers(AtomicInteger completedTransfers, Wallet from, Wallet to, long amount) {
        for (int i = 0; i < TRANSFERS_PER_THREAD; i++) {
            wallets.transfer(from.id(), to.id(), sar(amount));
            completedTransfers.incrementAndGet();
        }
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

    private static void lockHoldRow(Connection connection, UUID holdId) throws Exception {
        try (PreparedStatement lock = connection.prepareStatement("select id from hold where id = ? for update")) {
            lock.setObject(1, holdId);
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

    private void assertBalances(Wallet wallet, long available, long held) {
        WalletBalances balances = wallets.get(wallet.id());
        assertThat(balances.available()).isEqualTo(sar(available));
        assertThat(balances.held()).isEqualTo(sar(held));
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
