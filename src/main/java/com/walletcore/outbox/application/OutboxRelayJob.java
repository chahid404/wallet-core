package com.walletcore.outbox.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "outbox.relay-enabled", matchIfMissing = true)
class OutboxRelayJob {

    private final OutboxRelay relay;

    OutboxRelayJob(OutboxRelay relay) {
        this.relay = relay;
    }

    @Scheduled(fixedDelayString = "${outbox.relay-interval}")
    void publishUnpublishedEvents() {
        while (relay.publishOneBatch() == OutboxRelay.BATCH_SIZE) {
        }
    }
}
