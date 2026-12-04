package com.walletcore.payout.domain;

public enum PayoutStatus {
    REQUESTED, PROCESSING, SETTLED, FAILED, REVERSED;

    public boolean canMoveTo(PayoutStatus target) {
        return switch (this) {
            case REQUESTED -> target == PROCESSING || target == SETTLED;
            case PROCESSING -> target == SETTLED || target == FAILED || target == REQUESTED;
            case SETTLED -> target == REVERSED;
            case FAILED, REVERSED -> false;
        };
    }
}
