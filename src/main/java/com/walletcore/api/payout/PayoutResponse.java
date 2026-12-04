package com.walletcore.api.payout;

import java.time.Instant;
import java.util.UUID;

import com.walletcore.api.money.MoneyResponse;
import com.walletcore.payout.domain.Payout;

record PayoutResponse(UUID id, UUID walletId, MoneyResponse amount, String destination, String status,
                      int attempts, String failureReason, Instant createdAt, Instant updatedAt) {

    static PayoutResponse from(Payout payout) {
        return new PayoutResponse(
                payout.id(),
                payout.walletId(),
                MoneyResponse.from(payout.amount()),
                payout.destination(),
                payout.status().name(),
                payout.attempts(),
                payout.failureReason() == null ? null : payout.failureReason().name(),
                payout.createdAt(),
                payout.updatedAt());
    }
}
