package com.walletcore.api.wallet;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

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

import com.fasterxml.jackson.databind.JsonNode;
import com.walletcore.TestPostgres;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestPostgres.Config.class)
class WalletApiTest {

    private static final String PROBLEM_TYPE_PREFIX = "urn:wallet-core:problem:";

    @Autowired
    TestRestTemplate http;

    @LocalServerPort
    int port;

    @Test
    void createsAWalletAndReadsItBack() {
        ResponseEntity<JsonNode> created = post("/v1/wallets", "{\"ownerRef\": \"cust-1\", \"currency\": \"SAR\"}");

        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String id = created.getBody().get("id").asText();
        ResponseEntity<JsonNode> read = get("/v1/wallets/" + id);
        assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(read.getBody().get("ownerRef").asText()).isEqualTo("cust-1");
        assertThat(read.getBody().get("currency").asText()).isEqualTo("SAR");
        assertThat(read.getBody().get("available").get("amount").isIntegralNumber()).isTrue();
        assertThat(read.getBody().get("available").get("amount").asLong()).isZero();
        assertThat(read.getBody().get("available").get("currency").asText()).isEqualTo("SAR");
        assertThat(read.getBody().get("held").get("amount").asLong()).isZero();
        assertThat(read.getBody().get("createdAt").asText()).matches("\\d{4}-\\d{2}-\\d{2}T.*Z");
    }

    @Test
    void topUpThenBalanceShowsMinorUnits() {
        String id = newWallet();

        ResponseEntity<JsonNode> topUp = post("/v1/wallets/" + id + "/top-ups", money(1050, "SAR"));

        assertThat(topUp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(topUp.getBody().get("transactionId").asText()).isNotBlank();
        assertThat(availableOf(id)).isEqualTo(1050);
    }

    @Test
    void transferMovesMoneyBetweenWallets() {
        String source = newWallet();
        String destination = newWallet();
        post("/v1/wallets/" + source + "/top-ups", money(1000, "SAR"));

        ResponseEntity<JsonNode> transfer = post("/v1/transfers", transfer(source, destination, 300));

        assertThat(transfer.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(transfer.getBody().get("transactionId").asText()).isNotBlank();
        assertThat(availableOf(source)).isEqualTo(700);
        assertThat(availableOf(destination)).isEqualTo(300);
    }

    @Test
    void statementPagesThroughWithTheReturnedCursor() {
        String id = newWallet();
        for (int amount = 1; amount <= 5; amount++) {
            post("/v1/wallets/" + id + "/top-ups", money(amount, "SAR"));
        }

        List<Long> amountsSeen = new ArrayList<>();
        int requests = 0;
        String cursor = null;
        do {
            String query = "?limit=2" + (cursor == null ? "" : "&cursor=" + cursor);
            ResponseEntity<JsonNode> page = get("/v1/wallets/" + id + "/statement" + query);
            assertThat(page.getStatusCode()).isEqualTo(HttpStatus.OK);
            page.getBody().get("items").forEach(item -> amountsSeen.add(item.get("amount").get("amount").asLong()));
            JsonNode next = page.getBody().get("nextCursor");
            cursor = next.isNull() ? null : next.asText();
            requests++;
        } while (cursor != null);

        assertThat(amountsSeen).containsExactly(5L, 4L, 3L, 2L, 1L);
        assertThat(requests).isEqualTo(3);
    }

    @Test
    void statementItemsCarryTheirWireFields() {
        String id = newWallet();
        post("/v1/wallets/" + id + "/top-ups", money(7, "SAR"));

        JsonNode item = get("/v1/wallets/" + id + "/statement").getBody().get("items").get(0);

        assertThat(item.get("amount").get("amount").isIntegralNumber()).isTrue();
        assertThat(item.get("entryId").asLong()).isPositive();
        assertThat(item.get("transactionId").asText()).isNotBlank();
        assertThat(item.get("type").asText()).isEqualTo("TOP_UP");
        assertThat(item.get("amount").get("currency").asText()).isEqualTo("SAR");
        assertThat(item.get("createdAt").asText()).matches("\\d{4}-\\d{2}-\\d{2}T.*Z");
    }

    @Test
    void statementUsesTwentyAsDefaultLimit() {
        String id = newWallet();
        for (int amount = 1; amount <= 21; amount++) {
            post("/v1/wallets/" + id + "/top-ups", money(amount, "SAR"));
        }

        JsonNode page = get("/v1/wallets/" + id + "/statement").getBody();

        assertThat(page.get("items")).hasSize(20);
        assertThat(page.get("nextCursor").isNull()).isFalse();
    }

    @Test
    void overdraftIs422InsufficientFunds() {
        String source = newWallet();
        String destination = newWallet();

        ResponseEntity<JsonNode> response = post("/v1/transfers", transfer(source, destination, 1));

        assertProblem(response, HttpStatus.UNPROCESSABLE_ENTITY, "insufficient-funds");
        String body = response.getBody().toString();
        assertThat(body).doesNotContain("account");
        assertThat(body).doesNotContainPattern("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    @Test
    void unknownWalletIs404() {
        assertProblem(get("/v1/wallets/" + UUID.randomUUID()), HttpStatus.NOT_FOUND, "wallet-not-found");
    }

    @Test
    void sameWalletTransferIs422() {
        String id = newWallet();

        assertProblem(post("/v1/transfers", transfer(id, id, 10)),
                HttpStatus.UNPROCESSABLE_ENTITY, "same-wallet-transfer");
    }

    @Test
    void otherCurrencyIs422UnsupportedOnCreate() {
        assertProblem(post("/v1/wallets", "{\"ownerRef\": \"cust-1\", \"currency\": \"USD\"}"),
                HttpStatus.UNPROCESSABLE_ENTITY, "unsupported-currency");
    }

    @Test
    void currencyMismatchIs422OnTopUp() {
        String id = newWallet();

        assertProblem(post("/v1/wallets/" + id + "/top-ups", money(10, "USD")),
                HttpStatus.UNPROCESSABLE_ENTITY, "currency-mismatch");
    }

    @Test
    void fractionalAmountIs400() {
        assertInvalidRequest(post("/v1/wallets/" + newWallet() + "/top-ups",
                "{\"amount\": 10.5, \"currency\": \"SAR\"}"));
    }

    @Test
    void amountAsStringIs400() {
        assertInvalidRequest(post("/v1/wallets/" + newWallet() + "/top-ups",
                "{\"amount\": \"100\", \"currency\": \"SAR\"}"));
    }

    @Test
    void amountAboveTheMaximumIs400() {
        String id = newWallet();

        assertInvalidRequest(post("/v1/wallets/" + id + "/top-ups", money(1_000_000_000_001L, "SAR")));
        assertInvalidRequest(post("/v1/transfers", transfer(id, newWallet(), Long.MAX_VALUE)));
    }

    @Test
    void ownerRefWithControlCharacterIs400() {
        assertInvalidRequest(post("/v1/wallets", "{\"ownerRef\": \"a\\u0000\", \"currency\": \"SAR\"}"));
    }

    @Test
    void zeroAmountIs400() {
        assertInvalidRequest(post("/v1/wallets/" + newWallet() + "/top-ups", money(0, "SAR")));
    }

    @Test
    void negativeAmountIs400() {
        assertInvalidRequest(post("/v1/wallets/" + newWallet() + "/top-ups", money(-5, "SAR")));
    }

    @Test
    void amountBeyondLongIs400() {
        assertInvalidRequest(post("/v1/wallets/" + newWallet() + "/top-ups",
                "{\"amount\": 99999999999999999999999, \"currency\": \"SAR\"}"));
    }

    @Test
    void unknownCurrencyCodeIs400() {
        assertInvalidRequest(post("/v1/wallets/" + newWallet() + "/top-ups", money(10, "XXQ")));
    }

    @Test
    void missingAndNullFieldsAre400() {
        String id = newWallet();

        assertInvalidRequest(post("/v1/wallets/" + id + "/top-ups", "{}"));
        assertInvalidRequest(post("/v1/wallets/" + id + "/top-ups", "{\"amount\": null, \"currency\": null}"));
        assertInvalidRequest(post("/v1/wallets", "{\"ownerRef\": null, \"currency\": \"SAR\"}"));
        assertInvalidRequest(post("/v1/transfers", "{}"));
    }

    @Test
    void blankOrTooLongOwnerRefIs400() {
        assertInvalidRequest(post("/v1/wallets", "{\"ownerRef\": \"  \", \"currency\": \"SAR\"}"));
        assertInvalidRequest(post("/v1/wallets",
                "{\"ownerRef\": \"" + "x".repeat(101) + "\", \"currency\": \"SAR\"}"));
    }

    @Test
    void validationErrorsNameTheFields() {
        ResponseEntity<JsonNode> response = post("/v1/wallets", "{\"ownerRef\": \"\", \"currency\": \"XXQ\"}");

        List<String> fields = new ArrayList<>();
        response.getBody().get("errors").forEach(error -> fields.add(error.get("field").asText()));
        assertInvalidRequest(response);
        assertThat(fields).containsExactlyInAnyOrder("ownerRef", "currency");
    }

    @Test
    void malformedJsonIs400() {
        ResponseEntity<JsonNode> response = post("/v1/wallets", "{\"ownerRef\": ");

        assertInvalidRequest(response);
        assertThat(response.getBody().get("title").asText()).isEqualTo("Invalid request");
    }

    @Test
    void missingBodyIs400() {
        assertInvalidRequest(exchange(HttpMethod.POST, "/v1/wallets", null));
    }

    @Test
    void unknownExtraFieldIsIgnored() {
        assertThat(post("/v1/wallets", "{\"ownerRef\": \"c\", \"currency\": \"SAR\", \"extra\": 1}").getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void badUuidInPathIs400() {
        assertInvalidRequest(get("/v1/wallets/not-a-uuid"));
        assertInvalidRequest(post("/v1/transfers", transfer("not-a-uuid", "also-not", 10)));
    }

    @Test
    void badCursorIs400() {
        String id = newWallet();

        assertInvalidRequest(get("/v1/wallets/" + id + "/statement?cursor=%25%25%25"));
        assertInvalidRequest(get("/v1/wallets/" + id + "/statement?cursor=bm90LWEtbnVtYmVy"));
    }

    @Test
    void limitOutOfRangeIs400() {
        String id = newWallet();

        ResponseEntity<JsonNode> response = get("/v1/wallets/" + id + "/statement?limit=0");
        assertInvalidRequest(response);
        assertThat(response.getBody().get("errors").get(0).get("field").asText()).isEqualTo("limit");
        assertInvalidRequest(get("/v1/wallets/" + id + "/statement?limit=101"));
        assertInvalidRequest(get("/v1/wallets/" + id + "/statement?limit=abc"));
    }

    @Test
    void limitOfOneHundredIsAccepted() {
        assertThat(get("/v1/wallets/" + newWallet() + "/statement?limit=100").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void undecodableRawCursorIsIgnoredByTheContainerAndReturnsTheFirstPage() throws IOException {
        String id = newWallet();
        post("/v1/wallets/" + id + "/top-ups", money(5, "SAR"));

        String rawResponse;
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write(("GET /v1/wallets/" + id + "/statement?cursor=%%% HTTP/1.1\r\n"
                    + "Host: localhost\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            rawResponse = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }

        assertThat(rawResponse).startsWith("HTTP/1.1 200 ");
        assertThat(rawResponse).contains("\"TOP_UP\"");
    }

    @Test
    void wrongMethodKeepsStatus405() {
        ResponseEntity<JsonNode> response = exchange(HttpMethod.DELETE, "/v1/wallets/" + newWallet(), null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
    }

    @Test
    void wrongContentTypeKeepsStatus415() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.TEXT_PLAIN);
        headers.set("Idempotency-Key", UUID.randomUUID().toString());

        ResponseEntity<JsonNode> response = http.exchange(URI.create(http.getRootUri() + "/v1/wallets"),
                HttpMethod.POST, new HttpEntity<>("x", headers), JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
    }

    @Test
    void formEncodedBodyWithBadEscapeOnUnsupportedMethodIsA4xxProblem() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);

        ResponseEntity<JsonNode> response = http.exchange(URI.create(http.getRootUri() + "/v1/wallets"),
                HttpMethod.PUT, new HttpEntity<>("a=%%%", headers), JsonNode.class);

        assertThat(response.getStatusCode().is4xxClientError()).isTrue();
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
    }

    @Test
    void brokenMultipartBodyIsA4xxProblem() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("multipart/form-data; boundary=xyz"));
        headers.set("Idempotency-Key", UUID.randomUUID().toString());

        ResponseEntity<JsonNode> response = http.exchange(URI.create(http.getRootUri() + "/v1/wallets"),
                HttpMethod.POST, new HttpEntity<>("--xyz\r\nbroken", headers), JsonNode.class);

        assertThat(response.getStatusCode().is4xxClientError()).isTrue();
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
    }

    private String newWallet() {
        return post("/v1/wallets", "{\"ownerRef\": \"cust\", \"currency\": \"SAR\"}").getBody().get("id").asText();
    }

    private long availableOf(String walletId) {
        return get("/v1/wallets/" + walletId).getBody().get("available").get("amount").asLong();
    }

    private static String money(long amount, String currency) {
        return "{\"amount\": " + amount + ", \"currency\": \"" + currency + "\"}";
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

    private static void assertInvalidRequest(ResponseEntity<JsonNode> response) {
        assertProblem(response, HttpStatus.BAD_REQUEST, "invalid-request");
    }

    private static void assertProblem(ResponseEntity<JsonNode> response, HttpStatus status, String slug) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(response.getBody().get("type").asText()).isEqualTo(PROBLEM_TYPE_PREFIX + slug);
    }
}
