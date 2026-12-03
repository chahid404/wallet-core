package com.walletcore.api.statement;

import java.util.List;

import com.walletcore.api.statement.StatementCursor;
import com.walletcore.wallet.application.StatementPage;

public record StatementResponse(List<StatementItemResponse> items, String nextCursor) {

    public static StatementResponse from(StatementPage page) {
        String nextCursor = page.nextBeforeEntryId() == null
                ? null
                : new StatementCursor(page.nextBeforeEntryId()).encoded();
        return new StatementResponse(page.entries().stream().map(StatementItemResponse::from).toList(), nextCursor);
    }
}
