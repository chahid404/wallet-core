package com.walletcore.payout.domain;

import java.util.UUID;

public class PayoutStateConflictException extends RuntimeException {

    private final UUID payoutId;
    private final PayoutStatus status;

    public PayoutStateConflictException(UUID payoutId, PayoutStatus status) {
        super("Payout " + payoutId + " is " + status + " and cannot make this transition now");
        this.payoutId = payoutId;
        this.status = status;
    }

    public UUID payoutId() {
        return payoutId;
    }

    public PayoutStatus status() {
        return status;
    }
}
