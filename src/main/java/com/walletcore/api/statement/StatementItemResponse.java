package com.walletcore.api.statement;

import java.time.Instant;
import java.util.UUID;

import com.walletcore.api.money.MoneyResponse;
import com.walletcore.ledger.domain.LedgerEntry;

public record StatementItemResponse(long entryId, UUID transactionId, String type, MoneyResponse amount, Instant createdAt) {

    public static StatementItemResponse from(LedgerEntry entry) {
        return new StatementItemResponse(entry.id(), entry.transactionId(), entry.type(),
                MoneyResponse.from(entry.amount()), entry.createdAt());
    }
}
