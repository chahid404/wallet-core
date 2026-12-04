package com.walletcore.api.hold;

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

import com.fasterxml.jackson.databind.JsonNode;
import com.walletcore.TestClock;
import com.walletcore.TestPostgres;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestPostgres.Config.class)
class HoldApiTest {

    private static final String PROBLEM_TYPE_PREFIX = "urn:wallet-core:problem:";
    private static final String KEY_HEADER = "Idempotency-Key";

    @Autowired
    TestRestTemplate http;

    @Autowired
    TestClock clock;

    @Test
    void authorizeCaptureAndReadBack() {
        String walletId = fundedWallet(1000);

        ResponseEntity<JsonNode> authorized = post("/v1/wallets/" + walletId + "/holds", money(300));

        assertThat(authorized.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode hold = authorized.getBody();
        String holdId = hold.get("id").asText();
        assertThat(hold.get("walletId").asText()).isEqualTo(walletId);
        assertThat(hold.get("status").asText()).isEqualTo("AUTHORIZED");
        assertThat(hold.get("amount").get("amount").asLong()).isEqualTo(300);
        assertThat(hold.get("capturedAmount").get("amount").asLong()).isZero();
        assertThat(Instant.parse(hold.get("createdAt").asText())).isEqualTo(clock.instant());
        assertThat(Instant.parse(hold.get("expiresAt").asText())).isEqualTo(clock.instant().plus(Duration.ofDays(7)));

        ResponseEntity<JsonNode> captured = post("/v1/holds/" + holdId + "/capture", money(120));

        assertThat(captured.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(captured.getBody().get("status").asText()).isEqualTo("CAPTURED");
        assertThat(captured.getBody().get("capturedAmount").get("amount").asLong()).isEqualTo(120);
        ResponseEntity<JsonNode> read = get("/v1/holds/" + holdId);
        assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(read.getBody()).isEqualTo(captured.getBody());
        JsonNode wallet = get("/v1/wallets/" + walletId).getBody();
        assertThat(wallet.get("available").get("amount").asLong()).isEqualTo(880);
        assertThat(wallet.get("held").get("amount").asLong()).isZero();
    }

    @Test
    void releaseReturnsTheMoney() {
        String walletId = fundedWallet(1000);
        String holdId = authorize(walletId, 300);
        assertThat(availableOf(walletId)).isEqualTo(700);

        ResponseEntity<JsonNode> released = postWithoutBody("/v1/holds/" + holdId + "/release");

        assertThat(released.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(released.getBody().get("status").asText()).isEqualTo("RELEASED");
        assertThat(availableOf(walletId)).isEqualTo(1000);
    }

    @Test
    void authorizeWithoutFundsIs422() {
        String walletId = fundedWallet(100);

        assertProblem(post("/v1/wallets/" + walletId + "/holds", money(300)), HttpStatus.UNPROCESSABLE_ENTITY,
                "insufficient-funds");
        assertThat(availableOf(walletId)).isEqualTo(100);
        assertThat(heldOf(walletId)).isZero();
    }

    @Test
    void captureAboveTheHoldIs422() {
        String walletId = fundedWallet(1000);
        String holdId = authorize(walletId, 300);

        assertProblem(post("/v1/holds/" + holdId + "/capture", money(400)), HttpStatus.UNPROCESSABLE_ENTITY,
                "capture-exceeds-hold");
        assertNothingChanged(walletId, holdId, 700, 300, "AUTHORIZED");
    }

    @Test
    void secondCaptureIs409() {
        String walletId = fundedWallet(1000);
        String holdId = authorize(walletId, 300);
        post("/v1/holds/" + holdId + "/capture", money(120));

        ResponseEntity<JsonNode> second = post("/v1/holds/" + holdId + "/capture", money(50));

        assertProblem(second, HttpStatus.CONFLICT, "hold-state-conflict");
        assertThat(second.getBody().get("detail").asText()).isEqualTo("Hold " + holdId
                + " does not allow this operation: its status is CAPTURED or it has expired.");
        assertNothingChanged(walletId, holdId, 880, 0, "CAPTURED");
    }

    @Test
    void releaseAfterCaptureIs409() {
        String walletId = fundedWallet(1000);
        String holdId = authorize(walletId, 300);
        post("/v1/holds/" + holdId + "/capture", money(120));

        assertProblem(postWithoutBody("/v1/holds/" + holdId + "/release"), HttpStatus.CONFLICT,
                "hold-state-conflict");
        assertNothingChanged(walletId, holdId, 880, 0, "CAPTURED");
    }

    @Test
    void captureAfterExpiryIs409() {
        String walletId = fundedWallet(1000);
        String holdId = authorize(walletId, 300);
        clock.advance(Duration.ofDays(7));

        assertProblem(post("/v1/holds/" + holdId + "/capture", money(120)), HttpStatus.CONFLICT,
                "hold-state-conflict");
        assertNothingChanged(walletId, holdId, 700, 300, "AUTHORIZED");
    }

    @Test
    void unknownHoldIs404() {
        String unknown = UUID.randomUUID().toString();

        assertProblem(get("/v1/holds/" + unknown), HttpStatus.NOT_FOUND, "hold-not-found");
        assertProblem(post("/v1/holds/" + unknown + "/capture", money(10)), HttpStatus.NOT_FOUND, "hold-not-found");
        assertProblem(postWithoutBody("/v1/holds/" + unknown + "/release"), HttpStatus.NOT_FOUND, "hold-not-found");
    }

    @Test
    void authorizeOnUnknownWalletIs404() {
        assertProblem(post("/v1/wallets/" + UUID.randomUUID() + "/holds", money(10)), HttpStatus.NOT_FOUND,
                "wallet-not-found");
    }

    @Test
    void aHoldIdThatIsNotAUuidIs400() {
        assertProblem(get("/v1/holds/not-a-uuid"), HttpStatus.BAD_REQUEST, "invalid-request");
        assertProblem(post("/v1/holds/not-a-uuid/capture", money(10)), HttpStatus.BAD_REQUEST, "invalid-request");
        assertProblem(postWithoutBody("/v1/holds/not-a-uuid/release"), HttpStatus.BAD_REQUEST, "invalid-request");
    }

    @Test
    void invalidCaptureBodyIs400() {
        String holdId = authorize(fundedWallet(1000), 300);

        ResponseEntity<JsonNode> zero = post("/v1/holds/" + holdId + "/capture", money(0));
        ResponseEntity<JsonNode> noCurrency = post("/v1/holds/" + holdId + "/capture", "{\"amount\": 10}");

        assertProblem(zero, HttpStatus.BAD_REQUEST, "invalid-request");
        assertThat(zero.getBody().get("errors")).isNotEmpty();
        assertProblem(noCurrency, HttpStatus.BAD_REQUEST, "invalid-request");
        assertThat(noCurrency.getBody().get("errors")).isNotEmpty();
    }

    @Test
    void everyHoldPostNeedsAnIdempotencyKey() {
        String walletId = fundedWallet(1000);
        String holdId = authorize(walletId, 300);

        assertProblem(send(HttpMethod.POST, "/v1/wallets/" + walletId + "/holds", money(100), null),
                HttpStatus.BAD_REQUEST, "invalid-request");
        assertProblem(send(HttpMethod.POST, "/v1/holds/" + holdId + "/capture", money(100), null),
                HttpStatus.BAD_REQUEST, "invalid-request");
        assertProblem(send(HttpMethod.POST, "/v1/holds/" + holdId + "/release", null, null),
                HttpStatus.BAD_REQUEST, "invalid-request");
    }

    @Test
    void aReplayedCaptureReturnsTheFirstResponseAndMovesNoMoney() {
        String walletId = fundedWallet(1000);
        String holdId = authorize(walletId, 300);
        String key = UUID.randomUUID().toString();

        ResponseEntity<JsonNode> first = send(HttpMethod.POST, "/v1/holds/" + holdId + "/capture", money(120), key);
        ResponseEntity<JsonNode> replay = send(HttpMethod.POST, "/v1/holds/" + holdId + "/capture", money(120), key);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody()).isEqualTo(first.getBody());
        assertThat(entriesOfType(walletId, "HOLD_CAPTURE")).isEqualTo(1);
        assertThat(availableOf(walletId)).isEqualTo(880);
    }

    @Test
    void aRejectedCaptureLeavesTheKeyFreeForAnotherBody() {
        String walletId = fundedWallet(1000);
        String holdId = authorize(walletId, 300);
        String key = UUID.randomUUID().toString();

        ResponseEntity<JsonNode> rejected = send(HttpMethod.POST, "/v1/holds/" + holdId + "/capture", money(400), key);
        ResponseEntity<JsonNode> retried = send(HttpMethod.POST, "/v1/holds/" + holdId + "/capture", money(300), key);

        assertProblem(rejected, HttpStatus.UNPROCESSABLE_ENTITY, "capture-exceeds-hold");
        assertThat(availableOf(walletId)).isEqualTo(700);
        assertThat(heldOf(walletId)).isZero();
        assertThat(retried.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(retried.getBody().get("status").asText()).isEqualTo("CAPTURED");
    }

    @Test
    void holdMovementsAppearInTheStatement() {
        String walletId = fundedWallet(1000);
        String holdId = authorize(walletId, 300);
        post("/v1/holds/" + holdId + "/capture", money(120));

        JsonNode items = get("/v1/wallets/" + walletId + "/statement").getBody().get("items");

        assertThat(amountOfEntry(items, "HOLD_AUTHORIZE")).isEqualTo(-300);
        assertThat(amountOfEntry(items, "HOLD_CAPTURE")).isEqualTo(180);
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
        post("/v1/wallets/" + id + "/top-ups", money(amount));
        return id;
    }

    private String authorize(String walletId, long amount) {
        return post("/v1/wallets/" + walletId + "/holds", money(amount)).getBody().get("id").asText();
    }

    private void assertNothingChanged(String walletId, String holdId, long available, long held, String status) {
        assertThat(availableOf(walletId)).isEqualTo(available);
        assertThat(heldOf(walletId)).isEqualTo(held);
        assertThat(get("/v1/holds/" + holdId).getBody().get("status").asText()).isEqualTo(status);
    }

    private long heldOf(String walletId) {
        return get("/v1/wallets/" + walletId).getBody().get("held").get("amount").asLong();
    }

    private long availableOf(String walletId) {
        return get("/v1/wallets/" + walletId).getBody().get("available").get("amount").asLong();
    }

    private static String money(long amount) {
        return "{\"amount\": " + amount + ", \"currency\": \"SAR\"}";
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
