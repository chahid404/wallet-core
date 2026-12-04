package com.walletcore.payout.domain;

import java.util.UUID;

public class BankTimeoutException extends RuntimeException {

    public BankTimeoutException(UUID reference) {
        super("The bank did not answer for reference " + reference + " in time");
    }
}
