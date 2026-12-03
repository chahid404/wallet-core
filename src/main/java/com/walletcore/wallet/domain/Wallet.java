package com.walletcore.wallet.domain;

import java.time.Instant;
import java.util.Currency;
import java.util.UUID;

public record Wallet(UUID id, String ownerRef, Currency currency,
                     UUID availableAccountId, UUID heldAccountId, Instant createdAt) {
}
