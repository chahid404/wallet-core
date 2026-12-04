package com.walletcore.outbox.infrastructure;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

import com.walletcore.outbox.domain.OutboxEvent;

@Component
public class KafkaEventSender {

    private static final long LONGEST_WAIT_FOR_ACKS_SECONDS = 15;

    private final KafkaTemplate<String, String> kafka;

    public KafkaEventSender(KafkaTemplate<String, String> kafka) {
        this.kafka = kafka;
    }

    public void sendAllAndWaitForAcks(List<OutboxEvent> events) {
        List<CompletableFuture<SendResult<String, String>>> acks = events.stream().map(this::send).toList();
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(LONGEST_WAIT_FOR_ACKS_SECONDS);
        for (int i = 0; i < events.size(); i++) {
            waitForAck(events.get(i), acks.get(i), deadlineNanos);
        }
    }

    private CompletableFuture<SendResult<String, String>> send(OutboxEvent event) {
        try {
            return kafka.send(recordOf(event));
        } catch (RuntimeException e) {
            throw new IllegalStateException("Cannot send event " + event.eventId(), e);
        }
    }

    private static ProducerRecord<String, String> recordOf(OutboxEvent event) {
        ProducerRecord<String, String> record = new ProducerRecord<>(event.topic(), event.aggregateId(), event.payload());
        record.headers().add(new RecordHeader("event_id", event.eventId().toString().getBytes(UTF_8)));
        if (event.correlationId() != null) {
            record.headers().add(new RecordHeader("correlation_id", event.correlationId().getBytes(UTF_8)));
        }
        return record;
    }

    private static void waitForAck(OutboxEvent event, CompletableFuture<SendResult<String, String>> ack,
                                    long deadlineNanos) {
        try {
            ack.get(Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the ack of event " + event.eventId(), e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Kafka did not acknowledge event " + event.eventId(), e);
        }
    }
}
