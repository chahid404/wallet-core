package com.walletcore.outbox.infrastructure;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import com.walletcore.outbox.domain.OutboxEvent;

class KafkaEventSenderTest {

    @Test
    void aRefusedSendInTheMiddleOfTheBatchFailsTheBatchAndNamesItsEvent() {
        KafkaTemplate<String, String> kafka = mockedKafkaTemplate();
        CompletableFuture<SendResult<String, String>> acknowledged = CompletableFuture.completedFuture(null);
        CompletableFuture<SendResult<String, String>> refused = new CompletableFuture<>();
        refused.completeExceptionally(new IllegalStateException("broker refused"));
        when(kafka.send(ArgumentMatchers.<ProducerRecord<String, String>>any()))
                .thenReturn(acknowledged).thenReturn(refused).thenReturn(acknowledged);
        List<OutboxEvent> events = List.of(eventOn("first"), eventOn("second"), eventOn("third"));

        assertThatThrownBy(() -> new KafkaEventSender(kafka).sendAllAndWaitForAcks(events))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(events.get(1).eventId().toString());
    }

    private static OutboxEvent eventOn(String topic) {
        return new OutboxEvent(1, UUID.randomUUID(), "outbox.test." + topic, "key", "{}", null);
    }

    @SuppressWarnings("unchecked")
    private static KafkaTemplate<String, String> mockedKafkaTemplate() {
        return mock(KafkaTemplate.class);
    }
}
