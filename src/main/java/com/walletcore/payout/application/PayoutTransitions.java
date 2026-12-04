package com.walletcore.payout.application;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.walletcore.outbox.application.Outbox;
import com.walletcore.payout.domain.Payout;
import com.walletcore.payout.domain.PayoutStatus;
import com.walletcore.payout.domain.PayoutStatusChanged;

import io.micrometer.core.instrument.MeterRegistry;

@Component
class PayoutTransitions {

    private final Outbox outbox;
    private final MeterRegistry meters;

    PayoutTransitions(Outbox outbox, MeterRegistry meters) {
        this.outbox = outbox;
        this.meters = meters;
    }

    void record(PayoutStatus oldStatus, Payout current) {
        outbox.append(PayoutStatusChanged.TOPIC, current.id().toString(),
                new PayoutStatusChanged(current.id(), oldStatus, current.status(),
                        current.amount().minorUnits(), current.amount().currency().getCurrencyCode()));
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                meters.counter("payout.transitions", "status", current.status().name()).increment();
            }
        });
    }
}
