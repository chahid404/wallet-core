package com.walletcore.api.problem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.fasterxml.jackson.databind.JsonNode;
import com.walletcore.TestPostgres;
import com.walletcore.wallet.application.Wallets;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestPostgres.Config.class)
class InternalErrorApiTest {

    @Autowired
    TestRestTemplate http;

    @MockitoSpyBean
    Wallets wallets;

    @Test
    void unexpectedErrorIs500WithoutInternals() {
        doThrow(new IllegalStateException("secret-detail select * from wallet")).when(wallets).get(any());

        ResponseEntity<JsonNode> response = http.getForEntity("/v1/wallets/" + UUID.randomUUID(), JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(response.getBody().get("type").asText()).isEqualTo("urn:wallet-core:problem:internal-error");
        assertThat(response.getBody().get("title").asText()).isEqualTo("Internal error");
        assertThat(response.getBody().get("detail").asText()).isEqualTo("The server could not process the request.");
        assertThat(response.getBody().toString()).doesNotContain("secret-detail").doesNotContain("IllegalStateException");
    }
}
