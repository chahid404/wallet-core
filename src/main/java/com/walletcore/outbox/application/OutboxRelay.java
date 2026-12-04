package com.walletcore.outbox.application;

import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.walletcore.outbox.domain.OutboxEvent;
import com.walletcore.outbox.infrastructure.KafkaEventSender;
import com.walletcore.outbox.infrastructure.OutboxRepository;

@Service
public class OutboxRelay {

    static final int BATCH_SIZE = 100;

    private final OutboxRepository repository;
    private final KafkaEventSender sender;

    public OutboxRelay(OutboxRepository repository, KafkaEventSender sender) {
        this.repository = repository;
        this.sender = sender;
    }

    @Transactional
    public int publishOneBatch() {
        List<OutboxEvent> batch = repository.findUnpublishedForUpdateSkippingLocked(BATCH_SIZE);
        if (batch.isEmpty()) {
            return 0;
        }
        sender.sendAllAndWaitForAcks(batch);
        repository.markPublished(batch.stream().map(OutboxEvent::id).toList());
        return batch.size();
    }
}
