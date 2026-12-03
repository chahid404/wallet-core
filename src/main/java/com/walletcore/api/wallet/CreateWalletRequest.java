package com.walletcore.api.wallet;

import com.walletcore.api.money.KnownCurrency;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

record CreateWalletRequest(
        @NotBlank @Size(max = 100) @Pattern(regexp = "\\P{Cntrl}*", message = "must not contain control characters") String ownerRef,
        @NotNull @KnownCurrency String currency) {
}
