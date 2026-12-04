package com.walletcore.api.transfer;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.walletcore.TestPostgres;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestPostgres.Config.class)
class ParallelDebitsApiTest {

    private static final String INSUFFICIENT_FUNDS = "urn:wallet-core:problem:insufficient-funds";
    private static final int PARALLEL_DEBITS = 200;
    private static final int AFFORDABLE_DEBITS = 120;
    private static final long DEBIT_AMOUNT = 25;
    private static final long TOP_UP_AMOUNT = AFFORDABLE_DEBITS * DEBIT_AMOUNT;
    private static final long COLLECT_TIMEOUT_SECONDS = 60;
    private static final long START_TIMEOUT_SECONDS = 30;

    @Autowired
    TestRestTemplate http;

    @Autowired
    JdbcClient jdbc;

    @Test
    void twoHundredParallelDebitsNeverOverdraw() throws Exception {
        String source = newWallet();
        String destination = newWallet();
        assertThat(post("/v1/wallets/" + source + "/top-ups", money(TOP_UP_AMOUNT)).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);

        List<ResponseEntity<JsonNode>> responses = sendTogether(PARALLEL_DEBITS,
                () -> post("/v1/transfers", transfer(source, destination, DEBIT_AMOUNT)));

        assertThat(responses).hasSize(PARALLEL_DEBITS);
        assertThat(responses.stream()
                .collect(Collectors.groupingBy(ParallelDebitsApiTest::outcomeOf, Collectors.counting())))
                .isEqualTo(Map.of(
                        "201", (long) AFFORDABLE_DEBITS,
                        "422 " + INSUFFICIENT_FUNDS, (long) (PARALLEL_DEBITS - AFFORDABLE_DEBITS)));
        assertThat(availableOf(source)).isZero();
        assertThat(availableOf(destination)).isEqualTo(TOP_UP_AMOUNT);
        assertThat(entriesOfAvailableAccount(source)).isEqualTo(AFFORDABLE_DEBITS + 1);
        assertThat(jdbc.sql("select coalesce(sum(amount), 0) from ledger_entry").query(Long.class).single())
                .isZero();
        assertThat(availableAccountsWithBalanceDifferentFromJournal(source, destination)).isZero();
        assertThat(jdbc.sql("""
                select count(*) from (
                  select transaction_id from ledger_entry group by transaction_id having sum(amount) <> 0
                ) unbalanced""").query(Long.class).single()).isZero();
    }

    private List<ResponseEntity<JsonNode>> sendTogether(int count, Callable<ResponseEntity<JsonNode>> request)
            throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(count);
        try {
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                futures.add(pool.submit(() -> {
                    awaitStart(start);
                    return request.call();
                }));
            }
            start.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(COLLECT_TIMEOUT_SECONDS);
            List<ResponseEntity<JsonNode>> responses = new ArrayList<>();
            try {
                for (Future<ResponseEntity<JsonNode>> future : futures) {
                    responses.add(future.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS));
                }
            } catch (TimeoutException e) {
                long arrived = futures.stream().filter(Future::isDone).count();
                throw new AssertionError(arrived + " of " + count + " responses arrived within "
                        + COLLECT_TIMEOUT_SECONDS + " s", e);
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }

    private static void awaitStart(CountDownLatch start) throws InterruptedException {
        if (!start.await(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw new IllegalStateException("start signal not received within " + START_TIMEOUT_SECONDS + " s");
        }
    }

    private static String outcomeOf(ResponseEntity<JsonNode> response) {
        String problemType = response.getStatusCode().is2xxSuccessful() || response.getBody() == null
                ? "" : response.getBody().path("type").asText();
        return (response.getStatusCode().value() + " " + problemType).strip();
    }

    private long availableAccountsWithBalanceDifferentFromJournal(String firstWalletId, String secondWalletId) {
        return jdbc.sql("""
                select count(*) from account_balance b
                join wallet w on b.account_id = w.available_account_id
                where w.id in (?, ?)
                and b.balance <> (select coalesce(sum(e.amount), 0) from ledger_entry e
                                  where e.account_id = b.account_id)""")
                .params(UUID.fromString(firstWalletId), UUID.fromString(secondWalletId))
                .query(Long.class).single();
    }

    private long entriesOfAvailableAccount(String walletId) {
        return jdbc.sql("""
                select count(*) from ledger_entry e
                join wallet w on e.account_id = w.available_account_id
                where w.id = ?""").param(UUID.fromString(walletId)).query(Long.class).single();
    }

    private String newWallet() {
        return post("/v1/wallets", "{\"ownerRef\": \"cust\", \"currency\": \"SAR\"}").getBody().get("id").asText();
    }

    private long availableOf(String walletId) {
        return get("/v1/wallets/" + walletId).getBody().get("available").get("amount").asLong();
    }

    private static String money(long amount) {
        return "{\"amount\": " + amount + ", \"currency\": \"SAR\"}";
    }

    private static String transfer(String source, String destination, long amount) {
        return "{\"sourceWalletId\": \"" + source + "\", \"destinationWalletId\": \"" + destination
                + "\", \"amount\": " + amount + ", \"currency\": \"SAR\"}";
    }

    private ResponseEntity<JsonNode> get(String path) {
        return exchange(HttpMethod.GET, path, null);
    }

    private ResponseEntity<JsonNode> post(String path, String json) {
        return exchange(HttpMethod.POST, path, json);
    }

    private ResponseEntity<JsonNode> exchange(HttpMethod method, String path, String json) {
        HttpHeaders headers = new HttpHeaders();
        if (json != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        if (method == HttpMethod.POST) {
            headers.set("Idempotency-Key", UUID.randomUUID().toString());
        }
        return http.exchange(URI.create(http.getRootUri() + path), method, new HttpEntity<>(json, headers),
                JsonNode.class);
    }
}
