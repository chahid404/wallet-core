package com.walletcore.api.money;

import com.walletcore.ledger.domain.Money;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record MoneyRequest(
        @NotNull @Positive @Max(MAX_AMOUNT_MINOR_UNITS) Long amount,
        @NotNull @KnownCurrency String currency) {

    public static final long MAX_AMOUNT_MINOR_UNITS = 1_000_000_000_000L;

    public Money toMoney() {
        return Money.of(amount, currency);
    }
}
