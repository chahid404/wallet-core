package com.walletcore.reporting.application;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.walletcore.reporting.domain.MalformedEventException;
import com.walletcore.reporting.domain.PostedTransaction;
import com.walletcore.reporting.infrastructure.DailyVolumeRepository;

@Component
public class DailyVolumeProjection {

    private final DailyVolumeRepository repository;
    private final ObjectReader postedTransactionReader;

    public DailyVolumeProjection(DailyVolumeRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.postedTransactionReader = objectMapper.readerFor(PostedTransaction.class)
                .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    @KafkaListener(topics = "ledger.transaction.posted", groupId = "reporting",
            autoStartup = "${reporting.consumer-enabled:true}")
    @Transactional
    public void apply(@Payload(required = false) String payload,
                      @Header(name = "event_id", required = false) String eventId) {
        UUID id = parseEventId(eventId);
        PostedTransaction transaction = read(payload);
        if (!repository.markProcessed(id)) {
            return;
        }
        if (!transaction.isTransfer()) {
            return;
        }
        LocalDate day = LocalDate.ofInstant(transaction.createdAt(), ZoneOffset.UTC);
        transaction.creditedByCurrency().forEach((currency, amount) -> repository.add(day, currency, amount));
    }

    private static UUID parseEventId(String eventId) {
        if (eventId == null) {
            throw new MalformedEventException("The event_id header is missing");
        }
        try {
            return UUID.fromString(eventId);
        } catch (IllegalArgumentException e) {
            throw new MalformedEventException("The event_id header is not a UUID", e);
        }
    }

    private PostedTransaction read(String payload) {
        try {
            PostedTransaction transaction = payload == null ? null : postedTransactionReader.readValue(payload);
            if (transaction == null) {
                throw new MalformedEventException("The payload is empty");
            }
            return transaction;
        } catch (JsonProcessingException e) {
            throw new MalformedEventException("The payload is not a posted transaction", e);
        }
    }
}
