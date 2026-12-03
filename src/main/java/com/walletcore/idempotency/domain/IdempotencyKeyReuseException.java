package com.walletcore.idempotency.domain;

public class IdempotencyKeyReuseException extends RuntimeException {

    public IdempotencyKeyReuseException() {
        super("Idempotency key was already used with a different request");
    }
}
