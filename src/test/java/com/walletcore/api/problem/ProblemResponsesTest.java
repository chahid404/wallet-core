package com.walletcore.api.problem;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotWritableException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.ServletWebRequest;

import com.walletcore.payout.domain.PayoutStateConflictException;
import com.walletcore.payout.domain.PayoutStatus;
import com.walletcore.wallet.domain.HoldStateConflictException;
import com.walletcore.wallet.domain.HoldStatus;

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

    @Test
    void holdNotFoundIs404() {
        ResponseEntity<ProblemDetail> response = new ProblemResponses().holdNotFound();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().getType().toString()).isEqualTo("urn:wallet-core:problem:hold-not-found");
        assertThat(response.getBody().getTitle()).isEqualTo("Hold not found");
    }

    @Test
    void holdStateConflictIs409AndNamesTheHoldAndItsStatus() {
        UUID holdId = UUID.randomUUID();

        ResponseEntity<ProblemDetail> response = new ProblemResponses()
                .holdStateConflict(new HoldStateConflictException(holdId, HoldStatus.RELEASED));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().getType().toString()).isEqualTo("urn:wallet-core:problem:hold-state-conflict");
        assertThat(response.getBody().getTitle()).isEqualTo("Hold state conflict");
        assertThat(response.getBody().getDetail()).isEqualTo("Hold " + holdId
                + " does not allow this operation: its status is RELEASED or it has expired.");
    }

    @Test
    void payoutNotFoundIs404() {
        ResponseEntity<ProblemDetail> response = new ProblemResponses().payoutNotFound();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().getType().toString()).isEqualTo("urn:wallet-core:problem:payout-not-found");
        assertThat(response.getBody().getTitle()).isEqualTo("Payout not found");
    }

    @Test
    void payoutStateConflictIs409AndNamesThePayoutAndItsStatus() {
        UUID payoutId = UUID.randomUUID();

        ResponseEntity<ProblemDetail> response = new ProblemResponses()
                .payoutStateConflict(new PayoutStateConflictException(payoutId, PayoutStatus.FAILED));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().getType().toString()).isEqualTo("urn:wallet-core:problem:payout-state-conflict");
        assertThat(response.getBody().getTitle()).isEqualTo("Payout state conflict");
        assertThat(response.getBody().getDetail()).isEqualTo("Payout " + payoutId
                + " does not allow this operation: its status is FAILED.");
    }

    @Test
    void captureExceedsHoldIs422() {
        ResponseEntity<ProblemDetail> response = new ProblemResponses().captureExceedsHold();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(response.getBody().getType().toString()).isEqualTo("urn:wallet-core:problem:capture-exceeds-hold");
        assertThat(response.getBody().getTitle()).isEqualTo("Capture exceeds hold");
    }
}
