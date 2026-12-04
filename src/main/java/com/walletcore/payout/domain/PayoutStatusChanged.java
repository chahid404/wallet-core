package com.walletcore.payout.domain;

import java.util.UUID;

public record PayoutStatusChanged(UUID payoutId, PayoutStatus oldStatus, PayoutStatus newStatus, long amount,
                                  String currency) {

    public static final String TOPIC = "payout.status.changed";
}
