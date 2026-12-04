package com.walletcore.payout.infrastructure;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.walletcore.ledger.domain.Money;
import com.walletcore.payout.domain.BankPaymentStatus;
import com.walletcore.payout.domain.BankSubmitOutcome;
import com.walletcore.payout.domain.BankTimeoutException;

@Component
class MockBank implements BankClient {

    private final Random random;
    private final double timeoutRate;
    private final double processedBeforeTimeoutRate;
    private final double temporaryFailureRate;
    private final double rejectionRate;
    private final Map<UUID, BankSubmitOutcome> decidedByReference = new HashMap<>();

    MockBank(@Value("${payouts.mock-bank.seed}") long seed,
            @Value("${payouts.mock-bank.timeout-rate}") double timeoutRate,
            @Value("${payouts.mock-bank.processed-before-timeout-rate}") double processedBeforeTimeoutRate,
            @Value("${payouts.mock-bank.temporary-failure-rate}") double temporaryFailureRate,
            @Value("${payouts.mock-bank.rejection-rate}") double rejectionRate) {
        this.random = new Random(seed);
        this.timeoutRate = requireRate("payouts.mock-bank.timeout-rate", timeoutRate);
        this.processedBeforeTimeoutRate = requireRate("payouts.mock-bank.processed-before-timeout-rate", processedBeforeTimeoutRate);
        this.temporaryFailureRate = requireRate("payouts.mock-bank.temporary-failure-rate", temporaryFailureRate);
        this.rejectionRate = requireRate("payouts.mock-bank.rejection-rate", rejectionRate);
    }

    @Override
    public synchronized BankSubmitOutcome submit(UUID reference, Money amount, String destination) {
        BankSubmitOutcome firstOutcome = decidedByReference.get(reference);
        if (firstOutcome != null) {
            return firstOutcome;
        }
        if (happens(temporaryFailureRate)) {
            return BankSubmitOutcome.NOT_PROCESSED;
        }
        if (happens(timeoutRate)) {
            if (happens(processedBeforeTimeoutRate)) {
                decideAndRemember(reference);
            }
            throw new BankTimeoutException(reference);
        }
        return decideAndRemember(reference);
    }

    @Override
    public synchronized BankPaymentStatus status(UUID reference) {
        BankSubmitOutcome outcome = decidedByReference.get(reference);
        if (outcome == null) {
            return BankPaymentStatus.NOT_FOUND;
        }
        return outcome == BankSubmitOutcome.ACCEPTED ? BankPaymentStatus.SETTLED : BankPaymentStatus.REJECTED;
    }

    private BankSubmitOutcome decideAndRemember(UUID reference) {
        BankSubmitOutcome outcome = happens(rejectionRate) ? BankSubmitOutcome.REJECTED : BankSubmitOutcome.ACCEPTED;
        decidedByReference.put(reference, outcome);
        return outcome;
    }

    private boolean happens(double rate) {
        return random.nextDouble() < rate;
    }

    private static double requireRate(String name, double rate) {
        if (!(rate >= 0 && rate <= 1)) {
            throw new IllegalArgumentException(name + " must be between 0 and 1");
        }
        return rate;
    }
}
