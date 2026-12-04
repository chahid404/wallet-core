package com.walletcore.api.problem;

import java.net.URI;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import com.walletcore.api.idempotency.InvalidIdempotencyKeyException;
import com.walletcore.api.idempotency.RequestTooLargeException;
import com.walletcore.api.statement.InvalidCursorException;
import com.walletcore.idempotency.domain.IdempotencyKeyReuseException;
import com.walletcore.idempotency.domain.RequestInProgressException;
import com.walletcore.ledger.domain.InsufficientFundsException;
import com.walletcore.payout.domain.PayoutNotFoundException;
import com.walletcore.payout.domain.PayoutStateConflictException;
import com.walletcore.wallet.domain.CaptureExceedsHoldException;
import com.walletcore.wallet.domain.CurrencyMismatchException;
import com.walletcore.wallet.domain.HoldNotFoundException;
import com.walletcore.wallet.domain.HoldStateConflictException;
import com.walletcore.wallet.domain.SameWalletTransferException;
import com.walletcore.wallet.domain.UnsupportedCurrencyException;
import com.walletcore.wallet.domain.WalletNotFoundException;

@RestControllerAdvice
class ProblemResponses extends ResponseEntityExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ProblemResponses.class);
    private static final String INVALID_REQUEST_SLUG = "invalid-request";
    private static final String INVALID_REQUEST_TITLE = "Invalid request";
    private static final String TYPE_PREFIX = "urn:wallet-core:problem:";

    @ExceptionHandler(WalletNotFoundException.class)
    ResponseEntity<ProblemDetail> walletNotFound() {
        return problem(HttpStatus.NOT_FOUND, "wallet-not-found", "Wallet not found",
                "No wallet exists with the given id.");
    }

    @ExceptionHandler(HoldNotFoundException.class)
    ResponseEntity<ProblemDetail> holdNotFound() {
        return problem(HttpStatus.NOT_FOUND, "hold-not-found", "Hold not found",
                "No hold exists with the given id.");
    }

    @ExceptionHandler(HoldStateConflictException.class)
    ResponseEntity<ProblemDetail> holdStateConflict(HoldStateConflictException exception) {
        return problem(HttpStatus.CONFLICT, "hold-state-conflict", "Hold state conflict",
                "Hold " + exception.holdId() + " does not allow this operation: its status is "
                        + exception.status() + " or it has expired.");
    }

    @ExceptionHandler(PayoutNotFoundException.class)
    ResponseEntity<ProblemDetail> payoutNotFound() {
        return problem(HttpStatus.NOT_FOUND, "payout-not-found", "Payout not found",
                "No payout exists with the given id.");
    }

    @ExceptionHandler(PayoutStateConflictException.class)
    ResponseEntity<ProblemDetail> payoutStateConflict(PayoutStateConflictException exception) {
        return problem(HttpStatus.CONFLICT, "payout-state-conflict", "Payout state conflict",
                "Payout " + exception.payoutId() + " does not allow this operation: its status is "
                        + exception.status() + ".");
    }

    @ExceptionHandler(CaptureExceedsHoldException.class)
    ResponseEntity<ProblemDetail> captureExceedsHold() {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "capture-exceeds-hold", "Capture exceeds hold",
                "The capture amount is above the amount of the hold.");
    }

    @ExceptionHandler(InsufficientFundsException.class)
    ResponseEntity<ProblemDetail> insufficientFunds() {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "insufficient-funds", "Insufficient funds",
                "The wallet does not have enough available funds for this operation.");
    }

    @ExceptionHandler(CurrencyMismatchException.class)
    ResponseEntity<ProblemDetail> currencyMismatch() {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "currency-mismatch", "Currency mismatch",
                "The amount currency does not match the wallet currency.");
    }

    @ExceptionHandler(UnsupportedCurrencyException.class)
    ResponseEntity<ProblemDetail> unsupportedCurrency() {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "unsupported-currency", "Unsupported currency",
                "This currency is not supported for wallets.");
    }

    @ExceptionHandler(SameWalletTransferException.class)
    ResponseEntity<ProblemDetail> sameWalletTransfer() {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "same-wallet-transfer", "Same wallet transfer",
                "The source and destination wallets must differ.");
    }

    @ExceptionHandler(InvalidCursorException.class)
    ResponseEntity<ProblemDetail> invalidCursor() {
        return problem(HttpStatus.BAD_REQUEST, INVALID_REQUEST_SLUG, INVALID_REQUEST_TITLE,
                "The statement cursor is not valid.");
    }

    @ExceptionHandler(InvalidIdempotencyKeyException.class)
    ResponseEntity<ProblemDetail> invalidIdempotencyKey() {
        return problem(HttpStatus.BAD_REQUEST, INVALID_REQUEST_SLUG, INVALID_REQUEST_TITLE,
                "The Idempotency-Key header is required: 1 to 255 visible ASCII characters.");
    }

    @ExceptionHandler(IdempotencyKeyReuseException.class)
    ResponseEntity<ProblemDetail> idempotencyKeyReuse() {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency-key-reuse", "Idempotency key reuse",
                "This idempotency key was already used with a different request.");
    }

    @ExceptionHandler(RequestInProgressException.class)
    ResponseEntity<ProblemDetail> requestInProgress() {
        return problem(HttpStatus.CONFLICT, "request-in-progress", "Request in progress",
                "A request with this idempotency key is still being processed. Retry later.");
    }

    @ExceptionHandler(RequestTooLargeException.class)
    ResponseEntity<ProblemDetail> requestTooLarge() {
        return problem(HttpStatus.PAYLOAD_TOO_LARGE, "request-too-large", "Request too large",
                "The request body is larger than 16384 bytes.");
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> unexpected(Exception exception, WebRequest request) {
        return handleExceptionInternal(exception, null, new HttpHeaders(), HttpStatus.INTERNAL_SERVER_ERROR, request);
    }

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException exception,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<InvalidField> errors = exception.getBindingResult().getFieldErrors().stream()
                .map(ProblemResponses::fieldError)
                .toList();
        return invalidRequestWithErrors(exception, headers, status, request, errors);
    }

    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException exception,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<InvalidField> errors = exception.getParameterValidationResults().stream()
                .flatMap(result -> result.getResolvableErrors().stream()
                        .map(error -> new InvalidField(
                                String.valueOf(result.getMethodParameter().getParameterName()),
                                String.valueOf(error.getDefaultMessage()))))
                .toList();
        return invalidRequestWithErrors(exception, headers, status, request, errors);
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception exception, Object body, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        if (status.is5xxServerError()) {
            LOG.error("Unhandled exception", exception);
            return super.handleExceptionInternal(exception, internalErrorProblem(), headers, status, request);
        }
        ResponseEntity<Object> response = super.handleExceptionInternal(exception, body, headers, status, request);
        if (status.value() == HttpStatus.BAD_REQUEST.value() && response.getBody() instanceof ProblemDetail detail) {
            detail.setType(typeOf(INVALID_REQUEST_SLUG));
            detail.setTitle(INVALID_REQUEST_TITLE);
        }
        return response;
    }

    private ResponseEntity<Object> invalidRequestWithErrors(Exception exception, HttpHeaders headers,
            HttpStatusCode status, WebRequest request, List<InvalidField> errors) {
        ProblemDetail detail = ProblemDetail.forStatusAndDetail(status, "Request validation failed.");
        detail.setProperty("errors", errors);
        return handleExceptionInternal(exception, detail, headers, status, request);
    }

    private static InvalidField fieldError(FieldError error) {
        return new InvalidField(error.getField(), String.valueOf(error.getDefaultMessage()));
    }

    private static ProblemDetail internalErrorProblem() {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR,
                "The server could not process the request.");
        problem.setType(typeOf("internal-error"));
        problem.setTitle("Internal error");
        return problem;
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String slug, String title, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(typeOf(slug));
        problem.setTitle(title);
        return ResponseEntity.status(status).body(problem);
    }

    private static URI typeOf(String slug) {
        return URI.create(TYPE_PREFIX + slug);
    }
}
