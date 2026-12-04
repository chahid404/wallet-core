package com.walletcore.api.payout;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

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
import com.walletcore.TestClock;
import com.walletcore.TestPostgres;
import com.walletcore.api.money.MoneyRequest;
import com.walletcore.payout.application.PayoutProcessor;
import com.walletcore.payout.domain.BankSubmitOutcome;
import com.walletcore.payout.infrastructure.ScriptedBank;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestPostgres.Config.class, ScriptedBank.Config.class})
class PayoutApiTest {

    private static final String PROBLEM_TYPE_PREFIX = "urn:wallet-core:problem:";
    private static final String KEY_HEADER = "Idempotency-Key";
    private static final int MAX_PAYOUTS_TO_DRAIN = 1000;

    @Autowired
    TestRestTemplate http;

    @Autowired
    ScriptedBank bank;

    @Autowired
    PayoutProcessor processor;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TestClock clock;

    @Test
    void requestAndReadBack() {
        String walletId = fundedWallet(1000);

        ResponseEntity<JsonNode> requested = post("/v1/payouts", payoutBody(walletId, 300, "SAR", "DE89370400440532013000"));

        assertThat(requested.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        JsonNode payout = requested.getBody();
        assertThat(payout.get("walletId").asText()).isEqualTo(walletId);
        assertThat(payout.get("status").asText()).isEqualTo("REQUESTED");
        assertThat(payout.get("attempts").asInt()).isZero();
        assertThat(payout.get("amount").get("amount").asLong()).isEqualTo(300);
        assertThat(payout.get("amount").get("currency").asText()).isEqualTo("SAR");
        assertThat(payout.get("destination").asText()).isEqualTo("DE89370400440532013000");
        assertThat(payout.get("failureReason").isNull()).isTrue();
        assertThat(payout.get("createdAt").asText()).endsWith("Z");
        assertThat(payout.get("updatedAt").asText()).endsWith("Z");
        ResponseEntity<JsonNode> read = get("/v1/payouts/" + payout.get("id").asText());
        assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(read.getBody()).isEqualTo(payout);
        assertThat(availableOf(walletId)).isEqualTo(700);
    }

    @Test
    void aSettledPayoutCanBeReversed() {
        String walletId = fundedWallet(1000);
        Instant requestedAt = clock.instant();
        String payoutId = requestPayout(walletId, 300);
        clock.advance(Duration.ofSeconds(1));
        drainDuePayouts();
        JsonNode settled = get("/v1/payouts/" + payoutId).getBody();
        assertThat(settled.get("status").asText()).isEqualTo("SETTLED");
        assertThat(settled.get("attempts").asInt()).isEqualTo(1);
        assertThat(Instant.parse(settled.get("createdAt").asText())).isEqualTo(requestedAt);
        assertThat(Instant.parse(settled.get("updatedAt").asText())).isEqualTo(requestedAt.plusSeconds(1));
        assertThat(availableOf(walletId)).isEqualTo(700);

        ResponseEntity<JsonNode> reversed = postWithoutBody("/v1/payouts/" + payoutId + "/reversal");

        assertThat(reversed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(reversed.getBody().get("status").asText()).isEqualTo("REVERSED");
        assertThat(get("/v1/payouts/" + payoutId).getBody()).isEqualTo(reversed.getBody());
        assertThat(availableOf(walletId)).isEqualTo(1000);
    }

    @Test
    void aFailedPayoutShowsItsReason() {
        String walletId = fundedWallet(1000);
        String payoutId = requestPayout(walletId, 300);
        bank.scriptSubmits(UUID.fromString(payoutId), BankSubmitOutcome.REJECTED);

        drainDuePayouts();

        JsonNode payout = get("/v1/payouts/" + payoutId).getBody();
        assertThat(payout.get("status").asText()).isEqualTo("FAILED");
        assertThat(payout.get("failureReason").asText()).isEqualTo("REJECTED_BY_BANK");
        assertThat(availableOf(walletId)).isEqualTo(1000);
    }

    @Test
    void requestWithoutFundsIs422() {
        String walletId = fundedWallet(100);

        assertProblem(post("/v1/payouts", payoutBody(walletId, 300, "SAR", "acct")), HttpStatus.UNPROCESSABLE_ENTITY,
                "insufficient-funds");
        assertThat(availableOf(walletId)).isEqualTo(100);
        assertThat(payoutRowsOf(walletId)).isZero();
    }

    @Test
    void requestOnUnknownWalletIs404() {
        assertProblem(post("/v1/payouts", payoutBody(UUID.randomUUID().toString(), 300, "SAR", "acct")),
                HttpStatus.NOT_FOUND, "wallet-not-found");
    }

    @Test
    void requestInAnotherCurrencyIs422() {
        String walletId = fundedWallet(1000);

        assertProblem(post("/v1/payouts", payoutBody(walletId, 300, "USD", "acct")), HttpStatus.UNPROCESSABLE_ENTITY,
                "currency-mismatch");
        assertThat(availableOf(walletId)).isEqualTo(1000);
        assertThat(payoutRowsOf(walletId)).isZero();
    }

    @Test
    void reversalOfAPayoutThatIsNotSettledIs409() {
        String walletId = fundedWallet(1000);
        String payoutId = requestPayout(walletId, 300);

        ResponseEntity<JsonNode> reversal = postWithoutBody("/v1/payouts/" + payoutId + "/reversal");

        assertProblem(reversal, HttpStatus.CONFLICT, "payout-state-conflict");
        assertThat(reversal.getBody().get("detail").asText()).isEqualTo("Payout " + payoutId
                + " does not allow this operation: its status is REQUESTED.");
        assertThat(statusOf(payoutId)).isEqualTo("REQUESTED");
        assertThat(availableOf(walletId)).isEqualTo(700);
    }

    @Test
    void secondReversalIs409() {
        String walletId = fundedWallet(1000);
        String payoutId = requestPayout(walletId, 300);
        drainDuePayouts();
        postWithoutBody("/v1/payouts/" + payoutId + "/reversal");

        ResponseEntity<JsonNode> second = postWithoutBody("/v1/payouts/" + payoutId + "/reversal");

        assertProblem(second, HttpStatus.CONFLICT, "payout-state-conflict");
        assertThat(second.getBody().get("detail").asText()).isEqualTo("Payout " + payoutId
                + " does not allow this operation: its status is REVERSED.");
        assertThat(availableOf(walletId)).isEqualTo(1000);
    }

    @Test
    void unknownPayoutIs404() {
        String unknown = UUID.randomUUID().toString();

        assertProblem(get("/v1/payouts/" + unknown), HttpStatus.NOT_FOUND, "payout-not-found");
        assertProblem(postWithoutBody("/v1/payouts/" + unknown + "/reversal"), HttpStatus.NOT_FOUND,
                "payout-not-found");
    }

    @Test
    void aPayoutIdThatIsNotAUuidIs400() {
        assertProblem(get("/v1/payouts/not-a-uuid"), HttpStatus.BAD_REQUEST, "invalid-request");
        assertProblem(postWithoutBody("/v1/payouts/not-a-uuid/reversal"), HttpStatus.BAD_REQUEST, "invalid-request");
    }

    @Test
    void invalidRequestBodyIs400() {
        String walletId = fundedWallet(1000);
        String destinationOf65 = "d".repeat(65);

        assertInvalidBody(payoutBody(walletId, 0, "SAR", "acct"));
        assertInvalidBody("{\"walletId\": \"" + walletId + "\", \"amount\": 10, \"destination\": \"acct\"}");
        assertInvalidBody(payoutBody(walletId, 10, "SAR", "   "));
        assertInvalidBody(payoutBody(walletId, 10, "SAR", destinationOf65));
        assertInvalidBody(payoutBody(walletId, 10, "SAR", "\\u2003"));
        assertInvalidBody(payoutBody(walletId, 10, "SAR", "a\\u0000b"));
        assertInvalidBody(payoutBody(walletId, 10, "SAR", "a\\u0007b"));
        assertInvalidBody(payoutBody(walletId, MoneyRequest.MAX_AMOUNT_MINOR_UNITS + 1, "SAR", "acct"));
        assertInvalidBody(payoutBody(walletId, 10, "XYZ", "acct"));
        assertInvalidBody("{\"amount\": 10, \"currency\": \"SAR\", \"destination\": \"acct\"}");
        assertThat(payoutRowsOf(walletId)).isZero();
        assertThat(availableOf(walletId)).isEqualTo(1000);
    }

    @Test
    void everyPayoutPostNeedsAnIdempotencyKey() {
        String walletId = fundedWallet(1000);
        String payoutId = requestPayout(walletId, 300);
        drainDuePayouts();

        assertProblem(send(HttpMethod.POST, "/v1/payouts", payoutBody(walletId, 100, "SAR", "acct"), null),
                HttpStatus.BAD_REQUEST, "invalid-request");
        assertProblem(send(HttpMethod.POST, "/v1/payouts/" + payoutId + "/reversal", null, null),
                HttpStatus.BAD_REQUEST, "invalid-request");
        assertThat(payoutRowsOf(walletId)).isEqualTo(1);
        assertThat(statusOf(payoutId)).isEqualTo("SETTLED");
    }

    @Test
    void aReplayedRequestCreatesOnePayout() {
        String walletId = fundedWallet(1000);
        String key = UUID.randomUUID().toString();
        String body = payoutBody(walletId, 300, "SAR", "acct");

        ResponseEntity<JsonNode> first = send(HttpMethod.POST, "/v1/payouts", body, key);
        ResponseEntity<JsonNode> replay = send(HttpMethod.POST, "/v1/payouts", body, key);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(replay.getBody().get("id")).isEqualTo(first.getBody().get("id"));
        assertThat(payoutRowsOf(walletId)).isEqualTo(1);
        assertThat(availableOf(walletId)).isEqualTo(700);
    }

    @Test
    void aReplayedReversalMovesTheMoneyOnce() {
        String walletId = fundedWallet(1000);
        String payoutId = requestPayout(walletId, 300);
        drainDuePayouts();
        String key = UUID.randomUUID().toString();

        ResponseEntity<JsonNode> first = send(HttpMethod.POST, "/v1/payouts/" + payoutId + "/reversal", null, key);
        ResponseEntity<JsonNode> replay = send(HttpMethod.POST, "/v1/payouts/" + payoutId + "/reversal", null, key);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(entriesOfType(walletId, "PAYOUT_REVERSAL")).isEqualTo(1);
        assertThat(availableOf(walletId)).isEqualTo(1000);
    }

    @Test
    void sameKeyWithAnotherBodyIs422() {
        String walletId = fundedWallet(1000);
        String key = UUID.randomUUID().toString();
        send(HttpMethod.POST, "/v1/payouts", payoutBody(walletId, 300, "SAR", "acct"), key);

        ResponseEntity<JsonNode> other = send(HttpMethod.POST, "/v1/payouts", payoutBody(walletId, 400, "SAR", "acct"),
                key);

        assertProblem(other, HttpStatus.UNPROCESSABLE_ENTITY, "idempotency-key-reuse");
        assertThat(payoutRowsOf(walletId)).isEqualTo(1);
        assertThat(availableOf(walletId)).isEqualTo(700);
    }

    @Test
    void payoutMovementsAppearInTheStatement() {
        String walletId = fundedWallet(1000);
        String payoutId = requestPayout(walletId, 300);
        drainDuePayouts();
        postWithoutBody("/v1/payouts/" + payoutId + "/reversal");

        JsonNode items = get("/v1/wallets/" + walletId + "/statement").getBody().get("items");

        assertThat(amountOfEntry(items, "PAYOUT_REQUEST")).isEqualTo(-300);
        assertThat(amountOfEntry(items, "PAYOUT_REVERSAL")).isEqualTo(300);
    }

    private void drainDuePayouts() {
        for (int processed = 0; processed < MAX_PAYOUTS_TO_DRAIN; processed++) {
            if (!processor.processOneDuePayout()) {
                return;
            }
        }
        throw new AssertionError("Payouts were still due after " + MAX_PAYOUTS_TO_DRAIN + " runs");
    }

    private void assertInvalidBody(String body) {
        ResponseEntity<JsonNode> response = post("/v1/payouts", body);

        assertProblem(response, HttpStatus.BAD_REQUEST, "invalid-request");
        assertThat(response.getBody().get("errors")).isNotEmpty();
    }

    private long payoutRowsOf(String walletId) {
        return jdbc.sql("select count(*) from payout where wallet_id = :walletId")
                .param("walletId", UUID.fromString(walletId))
                .query(Long.class)
                .single();
    }

    private static long amountOfEntry(JsonNode items, String type) {
        for (JsonNode item : items) {
            if (item.get("type").asText().equals(type)) {
                return item.get("amount").get("amount").asLong();
            }
        }
        throw new AssertionError("No statement entry of type " + type);
    }

    private long entriesOfType(String walletId, String type) {
        long count = 0;
        for (JsonNode item : get("/v1/wallets/" + walletId + "/statement").getBody().get("items")) {
            if (item.get("type").asText().equals(type)) {
                count++;
            }
        }
        return count;
    }

    private String fundedWallet(long amount) {
        String id = post("/v1/wallets", "{\"ownerRef\": \"cust\", \"currency\": \"SAR\"}").getBody().get("id").asText();
        post("/v1/wallets/" + id + "/top-ups", "{\"amount\": " + amount + ", \"currency\": \"SAR\"}");
        return id;
    }

    private String requestPayout(String walletId, long amount) {
        return post("/v1/payouts", payoutBody(walletId, amount, "SAR", "acct")).getBody().get("id").asText();
    }

    private String statusOf(String payoutId) {
        return get("/v1/payouts/" + payoutId).getBody().get("status").asText();
    }

    private long availableOf(String walletId) {
        return get("/v1/wallets/" + walletId).getBody().get("available").get("amount").asLong();
    }

    private static String payoutBody(String walletId, long amount, String currency, String destination) {
        return "{\"walletId\": \"" + walletId + "\", \"amount\": " + amount + ", \"currency\": \"" + currency
                + "\", \"destination\": \"" + destination + "\"}";
    }

    private ResponseEntity<JsonNode> get(String path) {
        return send(HttpMethod.GET, path, null, null);
    }

    private ResponseEntity<JsonNode> post(String path, String json) {
        return send(HttpMethod.POST, path, json, UUID.randomUUID().toString());
    }

    private ResponseEntity<JsonNode> postWithoutBody(String path) {
        return send(HttpMethod.POST, path, null, UUID.randomUUID().toString());
    }

    private ResponseEntity<JsonNode> send(HttpMethod method, String path, String json, String key) {
        HttpHeaders headers = new HttpHeaders();
        if (json != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        if (key != null) {
            headers.set(KEY_HEADER, key);
        }
        return http.exchange(URI.create(http.getRootUri() + path), method, new HttpEntity<>(json, headers),
                JsonNode.class);
    }

    private static void assertProblem(ResponseEntity<JsonNode> response, HttpStatus status, String slug) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(response.getBody().get("type").asText()).isEqualTo(PROBLEM_TYPE_PREFIX + slug);
    }
}
