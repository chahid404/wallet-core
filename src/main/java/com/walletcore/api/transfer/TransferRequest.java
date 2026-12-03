package com.walletcore.api.transfer;

import java.util.UUID;

import com.walletcore.api.money.KnownCurrency;
import com.walletcore.api.money.MoneyRequest;
import com.walletcore.ledger.domain.Money;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

record TransferRequest(
        @NotNull UUID sourceWalletId,
        @NotNull UUID destinationWalletId,
        @NotNull @Positive @Max(MoneyRequest.MAX_AMOUNT_MINOR_UNITS) Long amount,
        @NotNull @KnownCurrency String currency) {

    Money toMoney() {
        return Money.of(amount, currency);
    }
}
