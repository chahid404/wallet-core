package com.walletcore.payout.application;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.walletcore.payout.domain.PayoutStatus;

import io.micrometer.core.instrument.MeterRegistry;

@Component
class PayoutTransitionCounter {

    private final MeterRegistry meters;

    PayoutTransitionCounter(MeterRegistry meters) {
        this.meters = meters;
    }

    void countAfterCommit(PayoutStatus target) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                meters.counter("payout.transitions", "status", target.name()).increment();
            }
        });
    }
}
