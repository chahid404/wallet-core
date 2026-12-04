package com.walletcore.outbox.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import com.walletcore.TestKafka;
import com.walletcore.TestPostgres;
import com.walletcore.outbox.infrastructure.KafkaEventSender;

import io.micrometer.core.instrument.MeterRegistry;

@SpringBootTest(properties = "spring.kafka.admin.auto-create=true")
@Import({TestPostgres.Config.class, TestKafka.Config.class})
class OutboxRelayTest {

    private static final String TOPIC = "outbox.test.relay";
    private static final int FULL_BATCH = OutboxRelay.BATCH_SIZE;
    private static final int MOST_CALLS_A_DRAIN_MAKES = 10_000;
    private static final Duration LONGEST_READ = Duration.ofSeconds(30);

    @TestConfiguration(proxyBeanMethods = false)
    static class RelayTestTopicConfig {

        @Bean
        NewTopic relayTestTopic() {
            return TopicBuilder.name(TOPIC).partitions(3).replicas(1).build();
        }
    }

    @Autowired
    OutboxRelay relay;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    Outbox outbox;

    @Autowired
    MeterRegistry meters;

    @MockitoSpyBean
    KafkaEventSender sender;

    @BeforeEach
    void skipTheBacklog() {
        TestKafka.skipTheBacklogOfOtherTests(jdbc);
    }

    @Test
    void anAppendedEventReachesKafkaWithItsKeyHeadersAndPayload() {
        String key = UUID.randomUUID().toString();
        String correlationId = UUID.randomUUID().toString();
        MDC.put("correlationId", correlationId);
        try {
            append(TOPIC, key, Map.of("hello", "world"));
        } finally {
            MDC.clear();
        }
        UUID eventId = eventIdOf(key);

        drain();

        List<ConsumerRecord<String, String>> records = recordsWithKey(key);
        assertThat(records).hasSize(1);
        ConsumerRecord<String, String> record = records.get(0);
        assertThat(record.value()).isEqualTo("{\"hello\": \"world\"}");
        assertThat(header(record, "event_id")).isEqualTo(eventId.toString());
        assertThat(header(record, "correlation_id")).isEqualTo(correlationId);
        assertThat(jdbc.sql("select published_at is not null from outbox_event where aggregate_id = ?")
                .param(key).query(Boolean.class).single()).isTrue();
    }

    @Test
    void anEventWithoutCorrelationIdHasNoSuchHeader() {
        String key = UUID.randomUUID().toString();
        append(TOPIC, key, Map.of("n", 1));

        drain();

        List<ConsumerRecord<String, String>> records = recordsWithKey(key);
        assertThat(records).hasSize(1);
        assertThat(records.get(0).headers().lastHeader("event_id")).isNotNull();
        assertThat(records.get(0).headers().lastHeader("correlation_id")).isNull();
    }

    @Test
    void eventsOfOneKeyArriveInIdOrder() {
        String key = UUID.randomUUID().toString();
        int count = 250;
        IntStream.range(0, count).forEach(i -> append(TOPIC, key, Map.of("n", i)));

        drain();

        List<ConsumerRecord<String, String>> records = recordsWithKey(key);
        assertThat(records).extracting(ConsumerRecord::partition).containsOnly(records.get(0).partition());
        assertThat(records).extracting(ConsumerRecord::value)
                .containsExactlyElementsOf(IntStream.range(0, count).mapToObj(i -> "{\"n\": " + i + "}").toList());
    }

    @Test
    void eventsOfOneKeyArriveInIdOrderWhateverOrderTheRowsWereStored() {
        String key = UUID.randomUUID().toString();
        int count = 5;
        tx.executeWithoutResult(s -> {
            List<Long> ids = jdbc.sql("select nextval('outbox_event_id_seq') from generate_series(1, ?)")
                    .param(count).query(Long.class).list();
            for (int rank = count - 1; rank >= 0; rank--) {
                jdbc.sql("""
                        insert into outbox_event (id, event_id, topic, aggregate_id, payload)
                        values (?, ?, ?, ?, ?::jsonb)""")
                        .params(ids.get(rank), UUID.randomUUID(), TOPIC, key, "{\"n\": " + rank + "}").update();
            }
        });

        drain();

        assertThat(recordsWithKey(key)).extracting(ConsumerRecord::value)
                .containsExactlyElementsOf(IntStream.range(0, count).mapToObj(i -> "{\"n\": " + i + "}").toList());
    }

    @Test
    void aPublishedEventIsNotSentAgain() {
        String key = UUID.randomUUID().toString();
        append(TOPIC, key, Map.of("n", 1));

        drain();
        drain();

        assertThat(recordsWithKey(key)).hasSize(1);
    }

    @Test
    void anEmptyBatchSendsNothing() {
        assertThat(relay.publishOneBatch()).isZero();

        verify(sender, never()).sendAllAndWaitForAcks(any());
    }

    @Test
    void oneFailedSendLeavesTheWholeBatchUnpublished() {
        String key = UUID.randomUUID().toString();
        append(TOPIC, key, Map.of("n", 1));
        doThrow(new IllegalStateException("send failed")).doCallRealMethod().when(sender).sendAllAndWaitForAcks(any());

        assertThatThrownBy(relay::publishOneBatch).isInstanceOf(IllegalStateException.class);

        assertThat(jdbc.sql("select published_at is null from outbox_event where aggregate_id = ?")
                .param(key).query(Boolean.class).single()).isTrue();

        drain();

        assertThat(jdbc.sql("select published_at is not null from outbox_event where aggregate_id = ?")
                .param(key).query(Boolean.class).single()).isTrue();
        assertThat(recordsWithKey(key)).hasSize(1);
    }

    @Test
    void twoRelaysNeverPublishTheSameRowTwice() throws Exception {
        int relays = 4;
        Set<String> keys = new HashSet<>();
        IntStream.range(0, 300).forEach(i -> {
            String key = UUID.randomUUID().toString();
            keys.add(key);
            append(TOPIC, key, Map.of("n", i));
        });
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(relays);
        try {
            List<Future<?>> drains = new ArrayList<>();
            for (int i = 0; i < relays; i++) {
                drains.add(pool.submit(() -> {
                    start.await(LONGEST_READ.toSeconds(), TimeUnit.SECONDS);
                    drain();
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> drain : drains) {
                drain.get(LONGEST_READ.toSeconds(), TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        Map<String, Integer> recordsPerKey = new HashMap<>();
        recordsWithKeys(keys).forEach(record -> recordsPerKey.merge(record.key(), 1, Integer::sum));
        assertThat(recordsPerKey).hasSize(300).allSatisfy((key, records) -> assertThat(records).isEqualTo(1));
    }

    @Test
    void theGaugeCountsUnpublishedRows() {
        assertThat(gaugeValue()).isEqualTo(unpublishedRowCount());

        append(TOPIC, UUID.randomUUID().toString(), Map.of("n", 1));

        assertThat(gaugeValue()).isEqualTo(unpublishedRowCount());
    }

    private double gaugeValue() {
        return meters.get("outbox.unpublished").gauge().value();
    }

    private long unpublishedRowCount() {
        return jdbc.sql("select count(*) from outbox_event where published_at is null").query(Long.class).single();
    }

    private void append(String topic, String key, Object payload) {
        tx.executeWithoutResult(s -> outbox.append(topic, key, payload));
    }

    private UUID eventIdOf(String key) {
        return jdbc.sql("select event_id from outbox_event where aggregate_id = ?")
                .param(key).query(UUID.class).single();
    }

    private void drain() {
        for (int calls = 0; calls < MOST_CALLS_A_DRAIN_MAKES; calls++) {
            if (relay.publishOneBatch() < FULL_BATCH) {
                return;
            }
        }
        throw new IllegalStateException("The relay still found full batches after " + MOST_CALLS_A_DRAIN_MAKES + " calls");
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        return new String(record.headers().lastHeader(name).value(), StandardCharsets.UTF_8);
    }

    private List<ConsumerRecord<String, String>> recordsWithKey(String key) {
        return recordsWithKeys(Set.of(key));
    }

    private List<ConsumerRecord<String, String>> recordsWithKeys(Set<String> keys) {
        return TestKafka.recordsWithKeys(TOPIC, keys, LONGEST_READ);
    }
}
