package com.walletcore.idempotency.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import com.walletcore.TestPostgres;
import com.walletcore.idempotency.domain.IdempotencyKeyReuseException;
import com.walletcore.idempotency.domain.RequestInProgressException;
import com.walletcore.idempotency.domain.StoredResponse;

import io.micrometer.core.instrument.MeterRegistry;

@SpringBootTest
@Import({TestPostgres.Config.class, IdempotentRequestsTest.FailingStep.class})
class IdempotentRequestsTest {

    private static final StoredResponse CREATED = new StoredResponse(201, "{\"id\":1}");
    private static final StoredResponse UNPROCESSABLE = new StoredResponse(422, "{}");

    @TestConfiguration(proxyBeanMethods = false)
    static class FailingStep {

        @Bean
        FailingBean failingBean() {
            return new FailingBean();
        }
    }

    static class FailingBean {

        @Transactional
        public void fail() {
            throw new IllegalStateException("inner failure");
        }
    }

    private final ExecutorService executor = Executors.newCachedThreadPool();

    @Autowired
    IdempotentRequests requests;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    MeterRegistry meters;

    @Autowired
    FailingBean failingBean;

    @AfterEach
    void stopThreads() {
        executor.shutdownNow();
    }

    @Test
    void firstAttemptRunsAndItsResponseIsStored() {
        String key = newKey();

        StoredResponse result = requests.run(key, hash(1), () -> CREATED);

        assertThat(result).isEqualTo(CREATED);
        assertThat(jdbc.sql("select response_status from idempotency_key where key = ?").param(key)
                .query(Integer.class).single()).isEqualTo(201);
        assertThat(jdbc.sql("select response_body from idempotency_key where key = ?").param(key)
                .query(String.class).single()).isEqualTo(CREATED.body());
    }

    @Test
    void sameKeyAndHashReplaysWithoutRunningAgain() {
        String key = newKey();
        AtomicInteger runs = new AtomicInteger();
        double before = meters.counter("idempotency.replays").count();

        requests.run(key, hash(1), () -> {
            runs.incrementAndGet();
            return CREATED;
        });
        StoredResponse replay = requests.run(key, hash(1), () -> {
            runs.incrementAndGet();
            return new StoredResponse(201, "other");
        });

        assertThat(replay).isEqualTo(CREATED);
        assertThat(runs).hasValue(1);
        assertThat(meters.counter("idempotency.replays").count() - before).isEqualTo(1.0);
    }

    @Test
    void sameKeyWithAnotherHashIsRejected() {
        String key = newKey();
        AtomicInteger runs = new AtomicInteger();
        requests.run(key, hash(1), () -> CREATED);

        assertThatThrownBy(() -> requests.run(key, hash(2), () -> {
            runs.incrementAndGet();
            return CREATED;
        })).isInstanceOf(IdempotencyKeyReuseException.class);
        assertThat(runs).hasValue(0);
    }

    @Test
    void aNonSuccessResponseIsReturnedButNothingIsStored() {
        String key = newKey();
        AtomicInteger runs = new AtomicInteger();

        StoredResponse result = requests.run(key, hash(1), () -> UNPROCESSABLE);

        assertThat(result).isEqualTo(UNPROCESSABLE);
        assertThat(rowsFor(key)).isZero();
        requests.run(key, hash(1), () -> {
            runs.incrementAndGet();
            return CREATED;
        });
        assertThat(runs).hasValue(1);
    }

    @Test
    void aNonSuccessResponseAfterAnInnerRollbackOnlyMarkIsStillReturned() {
        String key = newKey();

        StoredResponse result = requests.run(key, hash(1), () -> {
            try {
                failingBean.fail();
            } catch (IllegalStateException expected) {
                return UNPROCESSABLE;
            }
            return CREATED;
        });

        assertThat(result).isEqualTo(UNPROCESSABLE);
        assertThat(rowsFor(key)).isZero();
    }

    @Test
    void writesMadeByAFailedFirstAttemptAreRolledBack() {
        String key = newKey();
        String marker = newKey();

        requests.run(key, hash(1), () -> {
            jdbc.sql("insert into idempotency_key (key, request_hash) values (?, ?)")
                    .params(marker, hash(9)).update();
            return UNPROCESSABLE;
        });

        assertThat(rowsFor(marker)).isZero();
    }

    @Test
    void aThrowingFirstAttemptStoresNothingAndPropagates() {
        String key = newKey();

        assertThatThrownBy(() -> requests.run(key, hash(1), () -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class).hasMessage("boom");
        assertThat(rowsFor(key)).isZero();
    }

    @Test
    void aConcurrentDuplicateWaitsAndThenReplays() throws Exception {
        String key = newKey();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger secondRuns = new AtomicInteger();

        CompletableFuture<StoredResponse> first = CompletableFuture.supplyAsync(() ->
                requests.run(key, hash(1), () -> {
                    firstStarted.countDown();
                    awaitUnchecked(releaseFirst);
                    return CREATED;
                }), executor);
        assertThat(firstStarted.await(10, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<StoredResponse> second = CompletableFuture.supplyAsync(() ->
                requests.run(key, hash(1), () -> {
                    secondRuns.incrementAndGet();
                    return new StoredResponse(201, "second");
                }), executor);

        awaitSecondBlockedOnLock();
        releaseFirst.countDown();

        assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(CREATED);
        assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(CREATED);
        assertThat(secondRuns).hasValue(0);
    }

    @Test
    void aConcurrentDuplicateRunsAsFirstAttemptAfterTheFirstRollsBack() throws Exception {
        String key = newKey();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger secondRuns = new AtomicInteger();

        CompletableFuture<StoredResponse> first = CompletableFuture.supplyAsync(() ->
                requests.run(key, hash(1), () -> {
                    firstStarted.countDown();
                    awaitUnchecked(releaseFirst);
                    return UNPROCESSABLE;
                }), executor);
        assertThat(firstStarted.await(10, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<StoredResponse> second = CompletableFuture.supplyAsync(() ->
                requests.run(key, hash(1), () -> {
                    secondRuns.incrementAndGet();
                    return CREATED;
                }), executor);

        awaitSecondBlockedOnLock();
        releaseFirst.countDown();

        assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(UNPROCESSABLE);
        assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(CREATED);
        assertThat(secondRuns).hasValue(1);
        assertThat(jdbc.sql("select response_status from idempotency_key where key = ?").param(key)
                .query(Integer.class).single()).isEqualTo(201);
    }

    @Test
    void aDuplicateGivesUpAfterTheWaitLimitAndTheFirstAttemptStillCompletes() throws Exception {
        String key = newKey();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger secondRuns = new AtomicInteger();
        AtomicLong secondWaitedMillis = new AtomicLong();

        CompletableFuture<StoredResponse> first = CompletableFuture.supplyAsync(() ->
                requests.run(key, hash(1), () -> {
                    firstStarted.countDown();
                    awaitUnchecked(releaseFirst);
                    return CREATED;
                }), executor);
        assertThat(firstStarted.await(10, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<StoredResponse> second = CompletableFuture.supplyAsync(() -> {
            long started = System.nanoTime();
            try {
                return requests.run(key, hash(1), () -> {
                    secondRuns.incrementAndGet();
                    return new StoredResponse(201, "second");
                });
            } finally {
                secondWaitedMillis.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            }
        }, executor);

        assertThatThrownBy(() -> second.get(12, TimeUnit.SECONDS))
                .hasCauseInstanceOf(RequestInProgressException.class);
        releaseFirst.countDown();

        assertThat(secondWaitedMillis.get()).isBetween(4_000L, 9_000L);
        assertThat(secondRuns).hasValue(0);
        assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(CREATED);
        assertThat(jdbc.sql("select response_status from idempotency_key where key = ?").param(key)
                .query(Integer.class).single()).isEqualTo(201);
        assertThat(requests.run(key, hash(1), () -> new StoredResponse(201, "third"))).isEqualTo(CREATED);
    }

    @Test
    void theWaitLimitDoesNotApplyToLocksTakenByTheFirstAttempt() {
        AtomicReference<String> lockTimeoutInsideFirstAttempt = new AtomicReference<>();

        requests.run(newKey(), hash(1), () -> {
            lockTimeoutInsideFirstAttempt.set(jdbc.sql("show lock_timeout").query(String.class).single());
            return CREATED;
        });

        assertThat(lockTimeoutInsideFirstAttempt.get()).isEqualTo("0");
    }

    private void awaitSecondBlockedOnLock() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            int waiting = jdbc.sql("""
                    select count(*) from pg_stat_activity
                    where wait_event_type = 'Lock' and query like 'insert into idempotency_key%'""")
                    .query(Integer.class).single();
            if (waiting >= 1) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("no backend is waiting on an idempotency_key lock");
    }

    private int rowsFor(String key) {
        return jdbc.sql("select count(*) from idempotency_key where key = ?").param(key)
                .query(Integer.class).single();
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private static byte[] hash(int seed) {
        byte[] hash = new byte[32];
        Arrays.fill(hash, (byte) seed);
        return hash;
    }

    private static void awaitUnchecked(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch not released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
