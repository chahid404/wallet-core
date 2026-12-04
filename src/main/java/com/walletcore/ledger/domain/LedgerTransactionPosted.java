package com.walletcore.ledger.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record LedgerTransactionPosted(UUID transactionId, String type, Instant createdAt, List<Entry> entries) {

    public static final String TOPIC = "ledger.transaction.posted";

    public record Entry(UUID accountId, long amount, String currency) {
    }
}
