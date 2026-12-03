package com.walletcore.api.problem;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotWritableException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.ServletWebRequest;

class ProblemResponsesTest {

    @Test
    void springInternalErrorsBecomeInternalErrorProblems() throws Exception {
        ResponseEntity<Object> response = new ProblemResponses().handleException(
                new HttpMessageNotWritableException("secret-detail"), new ServletWebRequest(new MockHttpServletRequest(), new MockHttpServletResponse()));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        ProblemDetail problem = (ProblemDetail) response.getBody();
        assertThat(problem.getType().toString()).isEqualTo("urn:wallet-core:problem:internal-error");
        assertThat(problem.getTitle()).isEqualTo("Internal error");
        assertThat(problem.getDetail()).isEqualTo("The server could not process the request.");
        assertThat(problem.toString()).doesNotContain("secret-detail");
    }

    @Test
    void requestInProgressIs409() {
        ResponseEntity<ProblemDetail> response = new ProblemResponses().requestInProgress();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().getType().toString()).isEqualTo("urn:wallet-core:problem:request-in-progress");
        assertThat(response.getBody().getTitle()).isEqualTo("Request in progress");
        assertThat(response.getBody().getDetail())
                .isEqualTo("A request with this idempotency key is still being processed. Retry later.");
    }
}
