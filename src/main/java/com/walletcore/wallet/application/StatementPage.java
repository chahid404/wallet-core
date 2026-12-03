package com.walletcore.wallet.application;

import java.util.List;

import com.walletcore.ledger.domain.LedgerEntry;

public record StatementPage(List<LedgerEntry> entries, Long nextBeforeEntryId) {
}
