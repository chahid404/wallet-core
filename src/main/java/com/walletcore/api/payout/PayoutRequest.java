package com.walletcore.api.payout;

import java.util.UUID;

import com.walletcore.api.money.KnownCurrency;
import com.walletcore.api.money.MoneyRequest;
import com.walletcore.ledger.domain.Money;
import com.walletcore.payout.domain.Payout;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

record PayoutRequest(
        @NotNull UUID walletId,
        @NotNull @Positive @Max(MoneyRequest.MAX_AMOUNT_MINOR_UNITS) Long amount,
        @NotNull @KnownCurrency String currency,
        @NotNull @Pattern(regexp = Payout.DESTINATION_REGEX, message = "must be 1 to 64 printable ASCII characters and not blank") String destination) {

    Money toMoney() {
        return Money.of(amount, currency);
    }
}
