package com.walletcore.api.wallet;

import java.time.Instant;
import java.util.UUID;

import com.walletcore.api.money.MoneyResponse;
import com.walletcore.wallet.application.WalletBalances;

record WalletResponse(UUID id, String ownerRef, String currency,
                      MoneyResponse available, MoneyResponse held, Instant createdAt) {

    static WalletResponse from(WalletBalances balances) {
        return new WalletResponse(
                balances.wallet().id(),
                balances.wallet().ownerRef(),
                balances.wallet().currency().getCurrencyCode(),
                MoneyResponse.from(balances.available()),
                MoneyResponse.from(balances.held()),
                balances.wallet().createdAt());
    }
}
