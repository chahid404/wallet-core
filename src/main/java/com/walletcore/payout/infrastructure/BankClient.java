package com.walletcore.payout.infrastructure;

import java.util.UUID;

import com.walletcore.ledger.domain.Money;
import com.walletcore.payout.domain.BankPaymentStatus;
import com.walletcore.payout.domain.BankSubmitOutcome;

public interface BankClient {

    BankSubmitOutcome submit(UUID reference, Money amount, String destination);

    BankPaymentStatus status(UUID reference);
}
