package com.walletcore.wallet.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import com.walletcore.TestPostgres;
import com.walletcore.ledger.domain.Money;

@SpringBootTest
@Import(TestPostgres.Config.class)
class OppositeTransfersTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final int THREADS_PER_DIRECTION = 8;
    private static final int TRANSFERS_PER_THREAD = 50;
    private static final long FORWARD_AMOUNT = 3;
    private static final long BACKWARD_AMOUNT = 2;
    private static final long OPENING_BALANCE = 10_000;
    private static final long FINISH_TIMEOUT_SECONDS = 60;
    private static final long START_TIMEOUT_SECONDS = 30;

    @Autowired
    Wallets wallets;

    @Test
    void transfersInOppositeDirectionsNeverDeadlock() throws Exception {
        UUID walletA = wallets.create("owner-a", SAR).wallet().id();
        UUID walletB = wallets.create("owner-b", SAR).wallet().id();
        wallets.topUp(walletA, sar(OPENING_BALANCE));
        wallets.topUp(walletB, sar(OPENING_BALANCE));
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        AtomicInteger completedTransfers = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2 * THREADS_PER_DIRECTION);
        boolean finishedInTime;
        try {
            for (int i = 0; i < THREADS_PER_DIRECTION; i++) {
                pool.execute(() -> repeatTransfers(start, failures, completedTransfers,
                        walletA, walletB, FORWARD_AMOUNT));
                pool.execute(() -> repeatTransfers(start, failures, completedTransfers,
                        walletB, walletA, BACKWARD_AMOUNT));
            }
            start.countDown();
            pool.shutdown();
            finishedInTime = pool.awaitTermination(FINISH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        long transfersPerDirection = (long) THREADS_PER_DIRECTION * TRANSFERS_PER_THREAD;
        assertThat(failures.size()).as(() -> failures.size() + " failed transfers, first: " + describe(failures.get(0)))
                .isZero();
        assertThat(finishedInTime).as("all transfers finished within %d s", FINISH_TIMEOUT_SECONDS).isTrue();
        assertThat(completedTransfers).hasValue(2 * THREADS_PER_DIRECTION * TRANSFERS_PER_THREAD);
        Money availableA = wallets.get(walletA).available();
        Money availableB = wallets.get(walletB).available();
        assertThat(availableA)
                .isEqualTo(sar(OPENING_BALANCE - transfersPerDirection * FORWARD_AMOUNT
                        + transfersPerDirection * BACKWARD_AMOUNT));
        assertThat(availableB)
                .isEqualTo(sar(OPENING_BALANCE + transfersPerDirection * FORWARD_AMOUNT
                        - transfersPerDirection * BACKWARD_AMOUNT));
        assertThat(availableA.minorUnits() + availableB.minorUnits()).isEqualTo(2 * OPENING_BALANCE);
    }

    private void repeatTransfers(CountDownLatch start, List<Throwable> failures, AtomicInteger completedTransfers,
            UUID from, UUID to, long amount) {
        try {
            if (!start.await(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("start signal not received within " + START_TIMEOUT_SECONDS + " s");
            }
            for (int i = 0; i < TRANSFERS_PER_THREAD; i++) {
                try {
                    wallets.transfer(from, to, sar(amount));
                    completedTransfers.incrementAndGet();
                } catch (RuntimeException e) {
                    failures.add(e);
                }
            }
        } catch (Throwable t) {
            failures.add(t);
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

    private static Money sar(long minorUnits) {
        return new Money(minorUnits, SAR);
    }
}
