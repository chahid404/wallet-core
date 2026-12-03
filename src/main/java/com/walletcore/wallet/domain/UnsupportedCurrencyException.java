package com.walletcore.wallet.domain;

import java.util.Currency;

public class UnsupportedCurrencyException extends RuntimeException {

    public UnsupportedCurrencyException(Currency currency) {
        super("Currency " + currency + " is not supported");
    }
}
