package com.walletcore.idempotency.domain;

public record StoredResponse(int status, String body) {

    public boolean isSuccess() {
        return status >= 200 && status <= 299;
    }
}
