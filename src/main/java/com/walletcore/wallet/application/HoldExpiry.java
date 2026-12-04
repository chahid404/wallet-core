package com.walletcore.wallet.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

@Component
@ConditionalOnProperty(name = "holds.expiry-enabled", matchIfMissing = true)
class HoldExpiry {

    private final Holds holds;
    private final Counter expiredHolds;

    HoldExpiry(Holds holds, MeterRegistry meters) {
        this.holds = holds;
        this.expiredHolds = meters.counter("holds.expired");
    }

    @Scheduled(fixedDelayString = "${holds.expiry-interval}")
    void expireDueHolds() {
        while (holds.expireOneDueHold()) {
            expiredHolds.increment();
        }
    }
}
