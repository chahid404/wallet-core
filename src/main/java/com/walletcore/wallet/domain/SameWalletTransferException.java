package com.walletcore.wallet.domain;

import java.util.UUID;

public class SameWalletTransferException extends RuntimeException {

    public SameWalletTransferException(UUID walletId) {
        super("Cannot transfer from wallet " + walletId + " to itself");
    }
}
