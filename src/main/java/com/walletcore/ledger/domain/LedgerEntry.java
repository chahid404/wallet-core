package com.walletcore.ledger.domain;

import java.time.Instant;
import java.util.UUID;

public record LedgerEntry(long id, UUID transactionId, String type, Money amount, Instant createdAt) {
}
