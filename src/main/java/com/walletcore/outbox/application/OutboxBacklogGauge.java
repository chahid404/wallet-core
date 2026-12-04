package com.walletcore.outbox.application;

import org.springframework.stereotype.Component;

import com.walletcore.outbox.infrastructure.OutboxRepository;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

@Component
class OutboxBacklogGauge {

    OutboxBacklogGauge(MeterRegistry meters, OutboxRepository repository) {
        Gauge.builder("outbox.unpublished", repository, OutboxRepository::countUnpublished).register(meters);
    }
}
