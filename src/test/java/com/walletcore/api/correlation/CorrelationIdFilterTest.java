package com.walletcore.api.correlation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

import java.io.IOException;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import org.springframework.web.filter.OncePerRequestFilter;

import com.walletcore.TestPostgres;
import com.walletcore.wallet.application.Wallets;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestPostgres.Config.class)
@ExtendWith(OutputCaptureExtension.class)
class CorrelationIdFilterTest {

    private static final String HEADER = "X-Correlation-Id";
    private static final String SEND_ERROR_PATH = "/send-error-probe";

    @TestConfiguration(proxyBeanMethods = false)
    static class SendErrorProbeConfig {

        @Bean
        OncePerRequestFilter sendErrorProbe() {
            return new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                        FilterChain chain) throws IOException, ServletException {
                    if (request.getRequestURI().equals(SEND_ERROR_PATH)) {
                        response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                        return;
                    }
                    chain.doFilter(request, response);
                }
            };
        }
    }

    @Autowired
    TestRestTemplate http;

    @MockitoSpyBean
    Wallets wallets;

    @Test
    void echoesAValidClientId() {
        assertThat(correlationIdReturnedFor("abc-123")).isEqualTo("abc-123");
    }

    @Test
    void generatesAnIdWhenAbsent() {
        assertThat(UUID.fromString(correlationIdReturnedFor(null))).isNotNull();
    }

    @Test
    void replacesAnIdWithForbiddenCharacters() {
        String returned = correlationIdReturnedFor("bad id\"}");

        assertThat(UUID.fromString(returned)).isNotNull();
    }

    @Test
    void replacesAnIdLongerThan64Characters() {
        String returned = correlationIdReturnedFor("a".repeat(65));

        assertThat(UUID.fromString(returned)).isNotNull();
    }

    @Test
    void acceptsAnIdOfExactly64Characters() {
        String sixtyFour = "a".repeat(64);

        assertThat(correlationIdReturnedFor(sixtyFour)).isEqualTo(sixtyFour);
    }

    @Test
    void problemResponsesCarryTheIdToo() {
        ResponseEntity<String> response = get("/v1/wallets/" + UUID.randomUUID(), "trace-404");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getHeaders().getFirst(HEADER)).isEqualTo("trace-404");
    }

    @Test
    void containerErrorDispatchResponsesCarryTheIdToo() {
        ResponseEntity<String> response = get(SEND_ERROR_PATH, "trace-container");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getHeaders().getFirst(HEADER)).isEqualTo("trace-container");
    }

    @Test
    void logLinesCarryTheId(CapturedOutput output) {
        doThrow(new IllegalStateException("boom")).when(wallets).get(any());

        ResponseEntity<String> response = get("/v1/wallets/" + UUID.randomUUID(), "trace-me-1");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(output.getAll().lines())
                .anyMatch(line -> line.contains("\"correlationId\":\"trace-me-1\"") && line.contains("\"log\":{\"level\":\"ERROR\""));
    }

    @Test
    void rejectedIdIsNeverLogged(CapturedOutput output) {
        doThrow(new IllegalStateException("boom")).when(wallets).get(any());

        get("/v1/wallets/" + UUID.randomUUID(), "evil id\"}");

        assertThat(output.getAll()).doesNotContain("evil id");
    }

    private String correlationIdReturnedFor(String clientId) {
        return get("/v1/wallets/" + UUID.randomUUID(), clientId).getHeaders().getFirst(HEADER);
    }

    private ResponseEntity<String> get(String path, String clientId) {
        HttpHeaders headers = new HttpHeaders();
        if (clientId != null) {
            headers.set(HEADER, clientId);
        }
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }
}
