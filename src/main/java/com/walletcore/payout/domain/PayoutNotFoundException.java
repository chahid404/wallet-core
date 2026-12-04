package com.walletcore.payout.domain;

import java.util.UUID;

public class PayoutNotFoundException extends RuntimeException {

    private final UUID payoutId;

    public PayoutNotFoundException(UUID payoutId) {
        super("Payout " + payoutId + " not found");
        this.payoutId = payoutId;
    }

    public UUID payoutId() {
        return payoutId;
    }
}
