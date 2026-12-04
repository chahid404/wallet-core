package com.walletcore.payout.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.walletcore.ledger.application.Ledger;
import com.walletcore.ledger.domain.Money;
import com.walletcore.ledger.domain.Posting;
import com.walletcore.payout.domain.BankPaymentStatus;
import com.walletcore.payout.domain.BankSubmitOutcome;
import com.walletcore.payout.domain.BankTimeoutException;
import com.walletcore.payout.domain.Payout;
import com.walletcore.payout.domain.PayoutFailureReason;
import com.walletcore.payout.domain.PayoutStatus;
import com.walletcore.payout.domain.RetryPolicy;
import com.walletcore.payout.infrastructure.BankClient;
import com.walletcore.payout.infrastructure.PayoutRepository;
import com.walletcore.wallet.application.Wallets;
import com.walletcore.wallet.domain.Wallet;

@Service
public class PayoutProcessor {

    private static final Logger LOG = LoggerFactory.getLogger(PayoutProcessor.class);
    private static final String PAYOUT_CLEARING_ACCOUNT_CODE = "PAYOUT_CLEARING";
    private static final String BANK_ACCOUNT_CODE = "BANK";
    private static final String SETTLEMENT_TYPE = "PAYOUT_SETTLEMENT";
    private static final String REFUND_TYPE = "PAYOUT_REFUND";

    private final PayoutRepository payoutRepository;
    private final Wallets wallets;
    private final Ledger ledger;
    private final BankClient bank;
    private final Clock clock;
    private final TransactionTemplate transactions;
    private final PayoutTransitionCounter transitions;
    private final Duration reconciliationThreshold;
    private final RetryPolicy retryPolicy;

    public PayoutProcessor(PayoutRepository payoutRepository, Wallets wallets, Ledger ledger, BankClient bank,
            Clock clock, PlatformTransactionManager transactionManager, PayoutTransitionCounter transitions,
            @Value("${payouts.reconciliation-threshold}") Duration reconciliationThreshold,
            @Value("${payouts.max-attempts}") int maxAttempts,
            @Value("${payouts.retry-base-delay}") Duration retryBaseDelay,
            @Value("${payouts.retry-max-delay}") Duration retryMaxDelay,
            @Value("${payouts.retry-jitter-ratio}") double retryJitterRatio) {
        this.payoutRepository = payoutRepository;
        this.wallets = wallets;
        this.ledger = ledger;
        this.bank = bank;
        this.clock = clock;
        this.transactions = new TransactionTemplate(transactionManager);
        this.transitions = transitions;
        if (reconciliationThreshold.isZero() || reconciliationThreshold.isNegative()) {
            throw new IllegalArgumentException("payouts.reconciliation-threshold must be positive");
        }
        this.reconciliationThreshold = reconciliationThreshold;
        this.retryPolicy = new RetryPolicy(maxAttempts, retryBaseDelay, retryMaxDelay, retryJitterRatio);
    }

    public boolean processOneDuePayout() {
        requireNoActiveTransaction();
        Optional<Payout> claimed = transactions.execute(status -> claimOneDuePayout());
        if (claimed.isEmpty()) {
            return false;
        }
        Payout payout = claimed.get();
        BankSubmitOutcome outcome;
        try {
            outcome = bank.submit(payout.id(), payout.amount(), payout.destination());
        } catch (BankTimeoutException timeout) {
            LOG.warn("Bank timed out on payout {}; it stays PROCESSING until reconciliation", payout.id());
            return true;
        }
        transactions.executeWithoutResult(status -> recordOutcome(payout, outcome));
        return true;
    }

    public boolean reconcileOneStuckPayout() {
        requireNoActiveTransaction();
        Optional<Payout> leased = transactions.execute(status -> leaseOneStuckPayout());
        if (leased.isEmpty()) {
            return false;
        }
        Payout payout = leased.get();
        BankPaymentStatus bankStatus;
        try {
            bankStatus = bank.status(payout.id());
        } catch (BankTimeoutException timeout) {
            LOG.warn("Bank timed out on the status of payout {}; it is checked again after the lease", payout.id());
            return true;
        }
        transactions.executeWithoutResult(status -> recordBankStatus(payout, bankStatus));
        return true;
    }

    private static void requireNoActiveTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("The bank is called between two transactions: run without a transaction");
        }
    }

    private Optional<Payout> leaseOneStuckPayout() {
        Instant now = clock.instant();
        return payoutRepository.findOneDueForUpdateSkippingLocked(PayoutStatus.PROCESSING, now).map(due -> {
            Payout leased = due.checkAgainAt(now.plus(reconciliationThreshold));
            payoutRepository.update(leased);
            return leased;
        });
    }

    private Optional<Payout> claimOneDuePayout() {
        Instant now = clock.instant();
        return payoutRepository.findOneDueForUpdateSkippingLocked(PayoutStatus.REQUESTED, now).map(due -> {
            Payout claimed = due.claim(now, now.plus(reconciliationThreshold));
            payoutRepository.update(claimed);
            transitions.countAfterCommit(PayoutStatus.PROCESSING);
            return claimed;
        });
    }

    private void recordOutcome(Payout claimed, BankSubmitOutcome outcome) {
        switch (outcome) {
            case ACCEPTED -> settle(claimed);
            case REJECTED -> failAndRefund(claimed, PayoutFailureReason.REJECTED_BY_BANK);
            case NOT_PROCESSED -> retryOrFailAndRefund(claimed);
            default -> throw new IllegalStateException("Unknown bank outcome " + outcome);
        }
    }

    private void recordBankStatus(Payout leased, BankPaymentStatus bankStatus) {
        switch (bankStatus) {
            case SETTLED -> settle(leased);
            case REJECTED -> failAndRefund(leased, PayoutFailureReason.REJECTED_BY_BANK);
            case NOT_FOUND -> retryOrFailAndRefund(leased);
            case PENDING -> { }
            default -> throw new IllegalStateException("Unknown bank status " + bankStatus);
        }
    }

    private void settle(Payout paidAttempt) {
        Payout current = payoutRepository.findForUpdate(paidAttempt.id()).orElseThrow();
        if (!current.status().canMoveTo(PayoutStatus.SETTLED)) {
            reportPaidAnswerThatCannotSettle(paidAttempt, current);
            return;
        }
        payoutRepository.update(current.settle(clock.instant()));
        Money amount = current.amount();
        ledger.post(SETTLEMENT_TYPE, List.of(
                new Posting(ledger.systemAccount(PAYOUT_CLEARING_ACCOUNT_CODE, amount.currency()), amount.negate()),
                new Posting(ledger.systemAccount(BANK_ACCOUNT_CODE, amount.currency()), amount)));
        transitions.countAfterCommit(PayoutStatus.SETTLED);
    }

    private void failAndRefund(Payout claimed, PayoutFailureReason reason) {
        Payout failed = claimed.fail(reason, clock.instant());
        if (!storeIfStillClaimed(failed, claimed)) {
            return;
        }
        Money amount = claimed.amount();
        Wallet wallet = wallets.find(claimed.walletId());
        ledger.post(REFUND_TYPE, List.of(
                new Posting(ledger.systemAccount(PAYOUT_CLEARING_ACCOUNT_CODE, amount.currency()), amount.negate()),
                new Posting(wallet.availableAccountId(), amount)));
        transitions.countAfterCommit(PayoutStatus.FAILED);
    }

    private void retryOrFailAndRefund(Payout claimed) {
        if (!retryPolicy.allowsAttemptAfter(claimed.attempts())) {
            failAndRefund(claimed, PayoutFailureReason.ATTEMPTS_EXHAUSTED);
            return;
        }
        Instant now = clock.instant();
        Duration backoff = retryPolicy.delayAfter(claimed.attempts(), ThreadLocalRandom.current().nextDouble());
        Payout retry = claimed.retryAt(now.plus(backoff), now);
        if (storeIfStillClaimed(retry, claimed)) {
            transitions.countAfterCommit(PayoutStatus.REQUESTED);
        }
    }

    private void reportPaidAnswerThatCannotSettle(Payout paidAttempt, Payout current) {
        if (current.status() == PayoutStatus.FAILED) {
            LOG.error("The bank paid payout {} ({} minor units {}, attempt {}) after it was failed and refunded: "
                    + "the wallet got the money back and the bank has paid it out; this needs a manual correction",
                    paidAttempt.id(), paidAttempt.amount().minorUnits(),
                    paidAttempt.amount().currency().getCurrencyCode(), paidAttempt.attempts());
        } else {
            LOG.info("Dropped a paid answer for payout {} attempt {}: the payout is already {}",
                    paidAttempt.id(), paidAttempt.attempts(), current.status());
        }
    }

    private boolean storeIfStillClaimed(Payout next, Payout claimed) {
        boolean stored = payoutRepository.updateIfStillClaimed(next, claimed.attempts());
        if (!stored) {
            LOG.info("Dropped the outcome of payout {} attempt {}: it is no longer claimed by that attempt",
                    claimed.id(), claimed.attempts());
        }
        return stored;
    }
}
