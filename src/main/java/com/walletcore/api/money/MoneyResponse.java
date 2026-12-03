package com.walletcore.api.money;

import com.walletcore.ledger.domain.Money;

public record MoneyResponse(long amount, String currency) {

    public static MoneyResponse from(Money money) {
        return new MoneyResponse(money.minorUnits(), money.currency().getCurrencyCode());
    }
}
