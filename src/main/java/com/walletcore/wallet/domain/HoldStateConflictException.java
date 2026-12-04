package com.walletcore.wallet.domain;

import java.util.UUID;

public class HoldStateConflictException extends RuntimeException {

    private final UUID holdId;
    private final HoldStatus status;

    public HoldStateConflictException(UUID holdId, HoldStatus status) {
        super("Hold " + holdId + " is " + status + " and cannot make this transition now");
        this.holdId = holdId;
        this.status = status;
    }

    public UUID holdId() {
        return holdId;
    }

    public HoldStatus status() {
        return status;
    }
}
