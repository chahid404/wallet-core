package com.walletcore.payout.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "payouts.jobs-enabled", matchIfMissing = true)
class PayoutJobs {

    private final PayoutProcessor processor;

    PayoutJobs(PayoutProcessor processor) {
        this.processor = processor;
    }

    @Scheduled(fixedDelayString = "${payouts.worker-interval}")
    void processDuePayouts() {
        while (processor.processOneDuePayout()) {
        }
    }

    @Scheduled(fixedDelayString = "${payouts.reconciliation-interval}")
    void reconcileStuckPayouts() {
        while (processor.reconcileOneStuckPayout()) {
        }
    }
}
