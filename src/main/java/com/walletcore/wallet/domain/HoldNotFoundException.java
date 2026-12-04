package com.walletcore.wallet.domain;

import java.util.UUID;

public class HoldNotFoundException extends RuntimeException {

    private final UUID holdId;

    public HoldNotFoundException(UUID holdId) {
        super("Hold " + holdId + " not found");
        this.holdId = holdId;
    }

    public UUID holdId() {
        return holdId;
    }
}
