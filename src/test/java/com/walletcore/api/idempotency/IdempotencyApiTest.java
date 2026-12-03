package com.walletcore.api.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.walletcore.TestPostgres;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestPostgres.Config.class)
class IdempotencyApiTest {

    private static final String PROBLEM_TYPE_PREFIX = "urn:wallet-core:problem:";
    private static final String KEY_HEADER = "Idempotency-Key";
    private static final String CREATE_WALLET = "{\"ownerRef\": \"cust\", \"currency\": \"SAR\"}";
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    TestRestTemplate http;

    @Autowired
    JdbcClient jdbc;

    @LocalServerPort
    int port;

    @Test
    void replayReturnsTheSameStatusAndBodyAndBooksOnce() throws Exception {
        String wallet = newWallet();
        String key = newKey();

        ResponseEntity<String> first = post("/v1/wallets/" + wallet + "/top-ups", money(500), key);
        ResponseEntity<String> second = post("/v1/wallets/" + wallet + "/top-ups", money(500), key);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getBody()).isEqualTo(first.getBody());
        assertThat(json.readTree(second.getBody()).get("transactionId").asText())
                .isEqualTo(json.readTree(first.getBody()).get("transactionId").asText());
        assertThat(availableOf(wallet)).isEqualTo(500);
        assertThat(second.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
    }

    @Test
    void sameKeyWithAnotherBodyIsRejected() throws Exception {
        String wallet = newWallet();
        String key = newKey();
        post("/v1/wallets/" + wallet + "/top-ups", money(500), key);

        ResponseEntity<String> second = post("/v1/wallets/" + wallet + "/top-ups", money(600), key);

        assertProblem(second, HttpStatus.UNPROCESSABLE_ENTITY, "idempotency-key-reuse");
        assertThat(availableOf(wallet)).isEqualTo(500);
    }

    @Test
    void sameBodyWithOtherSpacingIsAnotherRequest() throws Exception {
        String wallet = newWallet();
        String key = newKey();
        post("/v1/wallets/" + wallet + "/top-ups", "{\"amount\": 500, \"currency\": \"SAR\"}", key);

        ResponseEntity<String> second = post("/v1/wallets/" + wallet + "/top-ups",
                "{\"amount\":500,\"currency\":\"SAR\"}", key);

        assertProblem(second, HttpStatus.UNPROCESSABLE_ENTITY, "idempotency-key-reuse");
    }

    @Test
    void sameKeyAndBodyOnAnotherPathIsRejected() throws Exception {
        String walletA = newWallet();
        String walletB = newWallet();
        String key = newKey();
        post("/v1/wallets/" + walletA + "/top-ups", money(500), key);

        ResponseEntity<String> second = post("/v1/wallets/" + walletB + "/top-ups", money(500), key);

        assertProblem(second, HttpStatus.UNPROCESSABLE_ENTITY, "idempotency-key-reuse");
        assertThat(availableOf(walletB)).isZero();
    }

    @Test
    void missingKeyIsRejected() throws Exception {
        String ownerRef = newKey();

        ResponseEntity<String> response = post("/v1/wallets", walletBody(ownerRef), null);

        assertProblem(response, HttpStatus.BAD_REQUEST, "invalid-request");
        assertThat(json.readTree(response.getBody()).get("detail").asText())
                .isEqualTo("The Idempotency-Key header is required: 1 to 255 visible ASCII characters.");
        assertThat(walletsOwnedBy(ownerRef)).isZero();
    }

    @Test
    void malformedKeysAreRejected() throws Exception {
        List<byte[]> keys = List.of(
                new byte[0],
                "x".repeat(256).getBytes(StandardCharsets.US_ASCII),
                "has space".getBytes(StandardCharsets.US_ASCII),
                "caf\u00e9".getBytes(StandardCharsets.UTF_8),
                "caf\u00e9".getBytes(StandardCharsets.ISO_8859_1));
        for (byte[] key : keys) {
            String ownerRef = newKey();

            RawResponse response = rawPost("/v1/wallets", walletBody(ownerRef).getBytes(StandardCharsets.UTF_8),
                    key, false);

            assertThat(response.status()).isEqualTo(400);
            assertThat(response.head()).contains("content-type: application/problem+json")
                    .contains("x-correlation-id: ");
            assertThat(response.raw()).contains("urn:wallet-core:problem:invalid-request");
            assertThat(walletsOwnedBy(ownerRef)).isZero();
        }
    }

    @Test
    void controlCharacterKeyIsAnsweredByTheServerBeforeTheFilter() throws Exception {
        RawResponse response = rawPost("/v1/wallets", CREATE_WALLET.getBytes(StandardCharsets.UTF_8),
                new byte[] {'b', 'a', 'd', 1, 'k'}, false);

        assertThat(response.status()).isEqualTo(400);
    }

    @Test
    void aKeyOfTwoHundredFiftyFiveCharactersIsAccepted() {
        assertThat(post("/v1/wallets", CREATE_WALLET, "k".repeat(255)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void aFailedRequestIsNotStoredAndTheRetryRuns() throws Exception {
        String source = newWallet();
        String destination = newWallet();
        String key = newKey();
        String transfer = transfer(source, destination, 100);

        assertProblem(post("/v1/transfers", transfer, key), HttpStatus.UNPROCESSABLE_ENTITY, "insufficient-funds");
        post("/v1/wallets/" + source + "/top-ups", money(250), newKey());
        ResponseEntity<String> retry = post("/v1/transfers", transfer, key);

        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(availableOf(source)).isEqualTo(150);
        assertThat(availableOf(destination)).isEqualTo(100);
    }

    @Test
    void aValidationFailureIsNotStored() throws Exception {
        String wallet = newWallet();
        String key = newKey();

        assertProblem(post("/v1/wallets/" + wallet + "/top-ups", money(0), key),
                HttpStatus.BAD_REQUEST, "invalid-request");
        assertThat(post("/v1/wallets/" + wallet + "/top-ups", money(5), newKey()).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertProblem(post("/v1/wallets/" + wallet + "/top-ups", money(0), key),
                HttpStatus.BAD_REQUEST, "invalid-request");
    }

    @Test
    void bodyOverTheLimitIsRejected() throws Exception {
        String key = newKey();

        assertProblem(post("/v1/wallets", padded(16_385), key), HttpStatus.PAYLOAD_TOO_LARGE, "request-too-large");
        assertThat(post("/v1/wallets", padded(16_384), newKey()).getStatusCode())
                .isNotEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        assertThat(keysStored(key)).isZero();
    }

    @Test
    void chunkedBodyOverTheLimitIsRejected() throws Exception {
        String key = newKey();

        RawResponse response = rawPost("/v1/wallets", padded(20_000).getBytes(StandardCharsets.UTF_8),
                key.getBytes(StandardCharsets.US_ASCII), true);

        assertThat(response.status()).isEqualTo(413);
        assertThat(response.raw()).contains("urn:wallet-core:problem:request-too-large");
        assertThat(keysStored(key)).isZero();
    }

    @Test
    void smallChunkedBodyIsAccepted() throws Exception {
        RawResponse response = rawPost("/v1/wallets", CREATE_WALLET.getBytes(StandardCharsets.UTF_8),
                newKey().getBytes(StandardCharsets.US_ASCII), true);

        assertThat(response.status()).isEqualTo(201);
    }

    @Test
    void sameKeyAndBodyWithAnotherQueryStringIsRejected() throws Exception {
        String key = newKey();
        post("/v1/wallets", CREATE_WALLET, key);

        assertProblem(post("/v1/wallets?x=1", CREATE_WALLET, key), HttpStatus.UNPROCESSABLE_ENTITY,
                "idempotency-key-reuse");
    }

    @Test
    void aFailedCommitSendsAnErrorAndNeverTheSuccessResponse() throws Exception {
        String key = newKey();
        String ownerRef = newKey();
        String name = "refuse_commit_" + UUID.randomUUID().toString().replace('-', '_');
        jdbc.sql("create function " + name + "() returns trigger language plpgsql as $$ begin "
                + "raise exception 'commit refused'; end $$").update();
        jdbc.sql("create constraint trigger " + name + " after insert on idempotency_key deferrable initially "
                + "deferred for each row when (new.key = '" + key + "') execute function " + name + "()").update();
        try {
            ResponseEntity<String> response = post("/v1/wallets", walletBody(ownerRef), key);

            assertProblem(response, HttpStatus.INTERNAL_SERVER_ERROR, "internal-error");
            assertThat(json.readTree(response.getBody()).has("id")).isFalse();
            assertThat(response.getHeaders().getFirst("X-Correlation-Id")).isNotBlank();
            assertThat(walletsOwnedBy(ownerRef)).isZero();
            assertThat(keysStored(key)).isZero();
        } finally {
            jdbc.sql("drop trigger if exists " + name + " on idempotency_key").update();
            jdbc.sql("drop function if exists " + name + "()").update();
        }
    }

    @Test
    void twentyParallelDuplicatesBookOneTransaction() throws Exception {
        String wallet = newWallet();
        String key = newKey();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(20);
        try {
            List<Future<ResponseEntity<String>>> calls = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                calls.add(executor.submit(() -> {
                    start.await();
                    return post("/v1/wallets/" + wallet + "/top-ups", money(100), key);
                }));
            }
            start.countDown();
            Set<String> bodies = new HashSet<>();
            for (Future<ResponseEntity<String>> call : calls) {
                ResponseEntity<String> response = call.get(30, TimeUnit.SECONDS);
                assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
                bodies.add(response.getBody());
            }
            assertThat(bodies).hasSize(1);
        } finally {
            executor.shutdownNow();
        }

        assertThat(availableOf(wallet)).isEqualTo(100);
        ResponseEntity<String> statement = get("/v1/wallets/" + wallet + "/statement");
        assertThat(json.readTree(statement.getBody()).get("items")).hasSize(1);
    }

    @Test
    void getRequestsNeedNoKey() throws Exception {
        String wallet = newWallet();

        assertThat(get("/v1/wallets/" + wallet).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void problemsFromTheFilterCarryTheCorrelationId() {
        ResponseEntity<String> response = post("/v1/wallets", CREATE_WALLET, null);

        assertThat(response.getHeaders().getFirst("X-Correlation-Id")).isNotBlank();
    }

    private static String padded(int bytes) {
        String prefix = "{\"ownerRef\": \"";
        String suffix = "\"}";
        return prefix + "x".repeat(bytes - prefix.length() - suffix.length()) + suffix;
    }

    private String newWallet() {
        try {
            return json.readTree(post("/v1/wallets", CREATE_WALLET, newKey()).getBody()).get("id").asText();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private long availableOf(String walletId) throws IOException {
        return json.readTree(get("/v1/wallets/" + walletId).getBody()).get("available").get("amount").asLong();
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private static String money(long amount) {
        return "{\"amount\": " + amount + ", \"currency\": \"SAR\"}";
    }

    private static String transfer(String source, String destination, long amount) {
        return "{\"sourceWalletId\": \"" + source + "\", \"destinationWalletId\": \"" + destination
                + "\", \"amount\": " + amount + ", \"currency\": \"SAR\"}";
    }

    private ResponseEntity<String> get(String path) {
        return http.exchange(URI.create(http.getRootUri() + path), HttpMethod.GET, HttpEntity.EMPTY, String.class);
    }

    private ResponseEntity<String> post(String path, String body, String key) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) {
            headers.set(KEY_HEADER, key);
        }
        return http.exchange(URI.create(http.getRootUri() + path), HttpMethod.POST, new HttpEntity<>(body, headers),
                String.class);
    }

    private record RawResponse(String raw) {

        int status() {
            return Integer.parseInt(raw.substring(9, 12));
        }

        String head() {
            return raw.substring(0, raw.indexOf("\r\n\r\n")).toLowerCase(Locale.ROOT);
        }
    }

    private RawResponse rawPost(String path, byte[] payload, byte[] key, boolean chunked) throws IOException {
        ByteArrayOutputStream request = new ByteArrayOutputStream();
        request.write(("POST " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                + "Content-Type: application/json\r\n" + KEY_HEADER + ": ").getBytes(StandardCharsets.ISO_8859_1));
        request.write(key);
        request.write((chunked ? "\r\nTransfer-Encoding: chunked\r\n\r\n"
                : "\r\nContent-Length: " + payload.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        if (chunked) {
            request.write((Integer.toHexString(payload.length) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            request.write(payload);
            request.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        } else {
            request.write(payload);
        }
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write(request.toByteArray());
            return new RawResponse(new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private String walletBody(String ownerRef) {
        return "{\"ownerRef\": \"" + ownerRef + "\", \"currency\": \"SAR\"}";
    }

    private int walletsOwnedBy(String ownerRef) {
        return jdbc.sql("select count(*) from wallet where owner_ref = ?").param(ownerRef)
                .query(Integer.class).single();
    }

    private int keysStored(String key) {
        return jdbc.sql("select count(*) from idempotency_key where key = ?").param(key)
                .query(Integer.class).single();
    }

    private void assertProblem(ResponseEntity<String> response, HttpStatus status, String slug) throws IOException {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        JsonNode body = json.readTree(response.getBody());
        assertThat(body.get("type").asText()).isEqualTo(PROBLEM_TYPE_PREFIX + slug);
    }
}
