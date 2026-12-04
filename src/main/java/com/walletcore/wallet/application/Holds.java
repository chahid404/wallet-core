package com.walletcore.wallet.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.walletcore.ledger.application.Ledger;
import com.walletcore.ledger.domain.Money;
import com.walletcore.ledger.domain.Posting;
import com.walletcore.wallet.domain.CurrencyMismatchException;
import com.walletcore.wallet.domain.Hold;
import com.walletcore.wallet.domain.HoldNotFoundException;
import com.walletcore.wallet.domain.Wallet;
import com.walletcore.wallet.domain.WalletNotFoundException;
import com.walletcore.wallet.infrastructure.HoldRepository;
import com.walletcore.wallet.infrastructure.WalletRepository;

@Service
public class Holds {

    private static final String CARD_SETTLEMENT_ACCOUNT_CODE = "CARD_SETTLEMENT";
    private static final String AUTHORIZE_TYPE = "HOLD_AUTHORIZE";
    private static final String CAPTURE_TYPE = "HOLD_CAPTURE";
    private static final String RELEASE_TYPE = "HOLD_RELEASE";
    private static final String EXPIRY_TYPE = "HOLD_EXPIRY";

    private final HoldRepository holdRepository;
    private final WalletRepository walletRepository;
    private final Ledger ledger;
    private final Clock clock;
    private final Duration ttl;

    public Holds(HoldRepository holdRepository, WalletRepository walletRepository, Ledger ledger, Clock clock,
            @Value("${holds.ttl}") Duration ttl) {
        this.holdRepository = holdRepository;
        this.walletRepository = walletRepository;
        this.ledger = ledger;
        this.clock = clock;
        this.ttl = ttl;
    }

    @Transactional
    public Hold authorize(UUID walletId, Money amount) {
        Wallet wallet = walletRepository.find(walletId).orElseThrow(() -> new WalletNotFoundException(walletId));
        requireCurrencyMatch(wallet.id(), wallet.currency(), amount);
        Hold hold = Hold.authorize(UUID.randomUUID(), walletId, amount, clock.instant(), ttl);
        ledger.post(AUTHORIZE_TYPE, List.of(
                new Posting(wallet.availableAccountId(), amount.negate()),
                new Posting(wallet.heldAccountId(), amount)));
        holdRepository.insert(hold);
        return hold;
    }

    @Transactional(readOnly = true)
    public Hold get(UUID holdId) {
        return holdRepository.find(holdId).orElseThrow(() -> new HoldNotFoundException(holdId));
    }

    @Transactional
    public Hold capture(UUID holdId, Money amount) {
        Hold hold = lock(holdId);
        requireCurrencyMatch(hold.walletId(), hold.amount().currency(), amount);
        Hold captured = hold.capture(amount, clock.instant());
        Wallet wallet = wallet(hold);
        Money remainder = captured.remainderAfterCapture();
        List<Posting> postings = new ArrayList<>();
        postings.add(new Posting(wallet.heldAccountId(), hold.amount().negate()));
        postings.add(new Posting(ledger.systemAccount(CARD_SETTLEMENT_ACCOUNT_CODE, wallet.currency()), amount));
        if (remainder.minorUnits() != 0) {
            postings.add(new Posting(wallet.availableAccountId(), remainder));
        }
        ledger.post(CAPTURE_TYPE, postings);
        holdRepository.update(captured);
        return captured;
    }

    @Transactional
    public Hold release(UUID holdId) {
        Hold hold = lock(holdId);
        Hold released = hold.release(clock.instant());
        Wallet wallet = wallet(hold);
        ledger.post(RELEASE_TYPE, List.of(
                new Posting(wallet.heldAccountId(), hold.amount().negate()),
                new Posting(wallet.availableAccountId(), hold.amount())));
        holdRepository.update(released);
        return released;
    }

    @Transactional
    public boolean expireOneDueHold() {
        Instant now = clock.instant();
        Optional<Hold> due = holdRepository.findOneDueForUpdateSkippingLocked(now);
        if (due.isEmpty()) {
            return false;
        }
        Hold hold = due.get();
        Hold expired = hold.expire(now);
        Wallet wallet = wallet(hold);
        ledger.post(EXPIRY_TYPE, List.of(
                new Posting(wallet.heldAccountId(), hold.amount().negate()),
                new Posting(wallet.availableAccountId(), hold.amount())));
        holdRepository.update(expired);
        return true;
    }

    private Hold lock(UUID holdId) {
        return holdRepository.findForUpdate(holdId).orElseThrow(() -> new HoldNotFoundException(holdId));
    }

    private Wallet wallet(Hold hold) {
        return walletRepository.find(hold.walletId()).orElseThrow(() -> new WalletNotFoundException(hold.walletId()));
    }

    private static void requireCurrencyMatch(UUID walletId, Currency walletCurrency, Money amount) {
        if (!walletCurrency.equals(amount.currency())) {
            throw new CurrencyMismatchException(walletId, walletCurrency, amount.currency());
        }
    }
}
