package com.walletcore.api.hold;

import java.time.Instant;
import java.util.UUID;

import com.walletcore.api.money.MoneyResponse;
import com.walletcore.wallet.domain.Hold;

record HoldResponse(UUID id, UUID walletId, MoneyResponse amount, MoneyResponse capturedAmount,
                    String status, Instant expiresAt, Instant createdAt) {

    static HoldResponse from(Hold hold) {
        return new HoldResponse(
                hold.id(),
                hold.walletId(),
                MoneyResponse.from(hold.amount()),
                MoneyResponse.from(hold.capturedAmount()),
                hold.status().name(),
                hold.expiresAt(),
                hold.createdAt());
    }
}
