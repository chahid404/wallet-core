package com.walletcore.outbox.domain;

import java.util.UUID;

public record OutboxEvent(long id, UUID eventId, String topic, String aggregateId, String payload,
                          String correlationId) {
}
