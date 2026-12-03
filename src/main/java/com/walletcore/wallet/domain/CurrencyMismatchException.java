package com.walletcore.wallet.domain;

import java.util.Currency;
import java.util.UUID;

public class CurrencyMismatchException extends RuntimeException {

    public CurrencyMismatchException(UUID walletId, Currency walletCurrency, Currency amountCurrency) {
        super("Wallet " + walletId + " holds " + walletCurrency + " but the amount is in " + amountCurrency);
    }
}
