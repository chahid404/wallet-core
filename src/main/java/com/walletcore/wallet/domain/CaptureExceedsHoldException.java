package com.walletcore.wallet.domain;

import java.util.UUID;

public class CaptureExceedsHoldException extends RuntimeException {

    private final UUID holdId;

    public CaptureExceedsHoldException(UUID holdId) {
        super("Capture is above the amount of hold " + holdId);
        this.holdId = holdId;
    }

    public UUID holdId() {
        return holdId;
    }
}
