package com.walletcore.reporting.domain;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public record PostedTransaction(String type, Instant createdAt, List<Entry> entries) {

    private static final String TRANSFER_TYPE = "TRANSFER";

    public PostedTransaction {
        if (createdAt == null || entries == null) {
            throw new MalformedEventException("A posted transaction needs createdAt and entries");
        }
        if (entries.stream().anyMatch(Objects::isNull)) {
            throw new MalformedEventException("A posted transaction has an empty entry");
        }
    }

    public record Entry(long amount, String currency) {

        public Entry {
            if (currency == null) {
                throw new MalformedEventException("An entry needs a currency");
            }
        }
    }

    public Map<String, Long> creditedByCurrency() {
        Map<String, Long> credited = new HashMap<>();
        for (Entry entry : entries) {
            if (entry.amount() > 0) {
                credited.merge(entry.currency(), entry.amount(), Math::addExact);
            }
        }
        return credited;
    }

    public boolean isTransfer() {
        return TRANSFER_TYPE.equals(type);
    }
}
