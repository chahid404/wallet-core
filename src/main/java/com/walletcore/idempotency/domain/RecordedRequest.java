package com.walletcore.idempotency.domain;

import java.security.MessageDigest;

public record RecordedRequest(byte[] requestHash, StoredResponse response) {

    public boolean isSameRequestAs(byte[] otherHash) {
        return MessageDigest.isEqual(requestHash, otherHash);
    }
}
