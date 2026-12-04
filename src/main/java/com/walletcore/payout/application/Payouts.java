package com.walletcore.payout.application;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.walletcore.ledger.application.Ledger;
import com.walletcore.ledger.domain.Money;
import com.walletcore.ledger.domain.Posting;
import com.walletcore.payout.domain.Payout;
import com.walletcore.payout.domain.PayoutNotFoundException;
import com.walletcore.payout.domain.PayoutStatus;
import com.walletcore.payout.infrastructure.PayoutRepository;
import com.walletcore.wallet.application.Wallets;
import com.walletcore.wallet.domain.CurrencyMismatchException;
import com.walletcore.wallet.domain.Wallet;

@Service
public class Payouts {

    private static final String PAYOUT_CLEARING_ACCOUNT_CODE = "PAYOUT_CLEARING";
    private static final String BANK_ACCOUNT_CODE = "BANK";
    private static final String REQUEST_TYPE = "PAYOUT_REQUEST";
    private static final String REVERSAL_TYPE = "PAYOUT_REVERSAL";

    private final PayoutRepository payoutRepository;
    private final Wallets wallets;
    private final Ledger ledger;
    private final PayoutTransitionCounter transitions;
    private final Clock clock;

    public Payouts(PayoutRepository payoutRepository, Wallets wallets, Ledger ledger,
            PayoutTransitionCounter transitions, Clock clock) {
        this.payoutRepository = payoutRepository;
        this.wallets = wallets;
        this.ledger = ledger;
        this.transitions = transitions;
        this.clock = clock;
    }

    @Transactional
    public Payout request(UUID walletId, Money amount, String destination) {
        Wallet wallet = wallets.find(walletId);
        if (!wallet.currency().equals(amount.currency())) {
            throw new CurrencyMismatchException(wallet.id(), wallet.currency(), amount.currency());
        }
        Payout payout = Payout.request(UUID.randomUUID(), walletId, amount, destination, clock.instant());
        ledger.post(REQUEST_TYPE, List.of(
                new Posting(wallet.availableAccountId(), amount.negate()),
                new Posting(ledger.systemAccount(PAYOUT_CLEARING_ACCOUNT_CODE, wallet.currency()), amount)));
        payoutRepository.insert(payout);
        transitions.countAfterCommit(PayoutStatus.REQUESTED);
        return payout;
    }

    @Transactional
    public Payout reverse(UUID payoutId) {
        Payout payout = payoutRepository.findForUpdate(payoutId)
                .orElseThrow(() -> new PayoutNotFoundException(payoutId));
        Payout reversed = payout.reverse(clock.instant());
        Wallet wallet = wallets.find(payout.walletId());
        Money amount = payout.amount();
        ledger.post(REVERSAL_TYPE, List.of(
                new Posting(ledger.systemAccount(BANK_ACCOUNT_CODE, amount.currency()), amount.negate()),
                new Posting(wallet.availableAccountId(), amount)));
        payoutRepository.update(reversed);
        transitions.countAfterCommit(PayoutStatus.REVERSED);
        return reversed;
    }

    @Transactional(readOnly = true)
    public Payout get(UUID payoutId) {
        return payoutRepository.find(payoutId).orElseThrow(() -> new PayoutNotFoundException(payoutId));
    }
}
