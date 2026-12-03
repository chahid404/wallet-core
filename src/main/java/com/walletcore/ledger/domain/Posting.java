package com.walletcore.ledger.domain;

import java.util.UUID;

public record Posting(UUID accountId, Money amount) {
}
