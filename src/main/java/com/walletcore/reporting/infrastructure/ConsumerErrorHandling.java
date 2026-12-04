package com.walletcore.reporting.infrastructure;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

import com.walletcore.reporting.domain.MalformedEventException;

@Configuration(proxyBeanMethods = false)
class ConsumerErrorHandling {

    private static final Logger LOG = LoggerFactory.getLogger(ConsumerErrorHandling.class);
    private static final int LOG_EVERY_NTH_ATTEMPT = 30;

    @Bean
    DefaultErrorHandler reportingErrorHandler(@Value("${reporting.retry-interval}") Duration retryInterval) {
        DefaultErrorHandler handler = new DefaultErrorHandler(
                (record, exception) -> LOG.error("Skipped a malformed record of {}-{} at offset {}, event_id {}: {}",
                        record.topic(), record.partition(), record.offset(), eventIdOf(record),
                        NestedExceptionUtils.getMostSpecificCause(exception).getMessage()),
                new FixedBackOff(retryInterval.toMillis(), FixedBackOff.UNLIMITED_ATTEMPTS));
        handler.setRetryListeners((record, exception, attempt) -> {
            if (attempt == 1 || attempt % LOG_EVERY_NTH_ATTEMPT == 0) {
                LOG.error("Attempt {} failed for {}-{} at offset {}; the partition waits",
                        attempt, record.topic(), record.partition(), record.offset(), exception);
            }
        });
        handler.addNotRetryableExceptions(MalformedEventException.class);
        return handler;
    }

    private static String eventIdOf(ConsumerRecord<?, ?> record) {
        Header header = record.headers().lastHeader("event_id");
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
