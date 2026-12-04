package com.walletcore.outbox.application;

import java.util.UUID;

import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.walletcore.outbox.infrastructure.OutboxRepository;

@Transactional(propagation = Propagation.MANDATORY)
@Service
public class Outbox {

    private static final String CORRELATION_ID_KEY = "correlationId";

    private final OutboxRepository repository;
    private final ObjectMapper objectMapper;

    public Outbox(OutboxRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper;
    }

    public void append(String topic, String aggregateId, Object payload) {
        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot write the payload of an event on " + topic, e);
        }
        repository.insert(UUID.randomUUID(), topic, aggregateId, payloadJson, MDC.get(CORRELATION_ID_KEY));
    }
}
