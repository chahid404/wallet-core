package com.walletcore.api.idempotency;

public class RequestTooLargeException extends RuntimeException {

    public RequestTooLargeException() {
        super("The request body is larger than the limit");
    }
}
