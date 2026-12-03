package com.walletcore.wallet.domain;

import java.util.UUID;

public class WalletNotFoundException extends RuntimeException {

    private final UUID walletId;

    public WalletNotFoundException(UUID walletId) {
        super("Wallet " + walletId + " not found");
        this.walletId = walletId;
    }

    public UUID walletId() {
        return walletId;
    }
}
