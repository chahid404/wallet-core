package com.walletcore.idempotency.application;

import java.util.function.Supplier;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import com.walletcore.idempotency.domain.IdempotencyKeyReuseException;
import com.walletcore.idempotency.domain.RecordedRequest;
import com.walletcore.idempotency.domain.StoredResponse;
import com.walletcore.idempotency.infrastructure.IdempotencyKeyRepository;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

@Service
public class IdempotentRequests {

    private final IdempotencyKeyRepository keys;
    private final Counter replays;

    public IdempotentRequests(IdempotencyKeyRepository keys, MeterRegistry meters) {
        this.keys = keys;
        this.replays = meters.counter("idempotency.replays");
    }

    @Transactional
    public StoredResponse run(String key, byte[] requestHash, Supplier<StoredResponse> firstAttempt) {
        if (!keys.insertIfAbsent(key, requestHash)) {
            RecordedRequest recorded = keys.find(key);
            if (!recorded.isSameRequestAs(requestHash)) {
                throw new IdempotencyKeyReuseException();
            }
            replays.increment();
            return recorded.response();
        }
        StoredResponse response = firstAttempt.get();
        if (response.isSuccess()) {
            keys.storeResponse(key, response);
        } else {
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
        }
        return response;
    }
}
