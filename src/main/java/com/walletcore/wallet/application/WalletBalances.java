package com.walletcore.wallet.application;

import com.walletcore.ledger.domain.Money;
import com.walletcore.wallet.domain.Wallet;

public record WalletBalances(Wallet wallet, Money available, Money held) {
}
