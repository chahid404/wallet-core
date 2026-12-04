package com.walletcore.reporting.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Currency;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.stubbing.Stubber;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.walletcore.TestKafka;
import com.walletcore.TestPostgres;
import com.walletcore.ledger.domain.Money;
import com.walletcore.outbox.application.OutboxRelay;
import com.walletcore.outbox.infrastructure.OutboxRepository;
import com.walletcore.reporting.infrastructure.DailyVolumeRepository;
import com.walletcore.wallet.application.Wallets;

@SpringBootTest(properties = {
        "reporting.consumer-enabled=true",
        "reporting.retry-interval=50ms",
        "spring.kafka.admin.auto-create=true"})
@Import({TestPostgres.Config.class, TestKafka.Config.class})
@ExtendWith(OutputCaptureExtension.class)
class OutboxToReportingTest {

    private static final String TOPIC = "ledger.transaction.posted";
    private static final int MOST_CALLS_A_DRAIN_MAKES = 10_000;
    private static final Currency SAR = Currency.getInstance("SAR");
    private static final Duration LONGEST_WAIT = Duration.ofSeconds(60);

    @Autowired
    Wallets wallets;

    @Autowired
    OutboxRelay relay;

    @Autowired
    JdbcClient jdbc;

    @MockitoSpyBean
    OutboxRepository outboxRepository;

    @MockitoSpyBean
    DailyVolumeRepository dailyVolumeRepository;

    @Autowired
    KafkaTemplate<String, String> kafka;

    private LocalDate dayTheTestStarted;

    @BeforeEach
    void skipTheBacklogAndReachAQuietState() {
        dayTheTestStarted = LocalDate.now(ZoneOffset.UTC);
        TestKafka.skipTheBacklogOfOtherTests(jdbc);
        publishEverythingAndWaitUntilConsumed();
    }

    @Test
    void aRelayCrashAfterTheSendResendsAndTheConsumerCountsOnce() {
        long before = sarTotalSinceTheTestStarted();
        UUID walletA = wallets.create("crash-a", SAR).wallet().id();
        UUID walletB = wallets.create("crash-b", SAR).wallet().id();
        wallets.topUp(walletA, sar(1000));
        UUID transactionId = wallets.transfer(walletA, walletB, sar(700));
        UUID eventId = eventIdOf(transactionId);
        doThrow(new IllegalStateException("crash after send")).doCallRealMethod()
                .when(outboxRepository).markPublished(any());

        assertThatThrownBy(relay::publishOneBatch).isInstanceOf(IllegalStateException.class);

        assertThat(isPublished(eventId)).isFalse();
        await("the first send is consumed").atMost(LONGEST_WAIT).until(() -> isProcessed(eventId));

        publishEverythingAndWaitUntilConsumed();

        assertThat(isPublished(eventId)).isTrue();
        assertThat(recordsWithKey(transactionId)).hasSize(2);
        assertThat(sarTotalSinceTheTestStarted()).isEqualTo(before + 700);
        assertThat(jdbc.sql("select count(*) from processed_event where event_id = ?")
                .param(eventId).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void thePayloadTheLedgerWritesIsThePayloadReportingReads() {
        long before = sarTotalSinceTheTestStarted();
        long amount = ThreadLocalRandom.current().nextLong(1, 10_000);
        UUID source = wallets.create("contract-a", SAR).wallet().id();
        UUID destination = wallets.create("contract-b", SAR).wallet().id();
        wallets.topUp(source, sar(amount));
        wallets.transfer(source, destination, sar(amount));

        publishEverythingAndWaitUntilConsumed();

        assertThat(sarTotalSinceTheTestStarted()).isEqualTo(before + amount);
    }

    @Test
    void aMalformedRecordIsSkippedAndTheNextOneIsCounted(CapturedOutput output) {
        LocalDate day = anUnusedDay();
        String key = UUID.randomUUID().toString();
        UUID brokenEventId = UUID.randomUUID();
        UUID validEventId = UUID.randomUUID();

        send(key, brokenEventId, "{not json");
        send(key, validEventId, transferJson(day + "T10:00:00Z", 700));

        await("the valid record behind the broken one is counted").atMost(LONGEST_WAIT)
                .until(() -> isProcessed(validEventId));
        assertThat(totalOn(day)).isEqualTo(700);
        assertThat(isProcessed(brokenEventId)).isFalse();
        assertThat(output.getAll()).containsPattern("ERROR.*Skipped a malformed record.*event_id " + brokenEventId);
    }

    @Test
    void aFailingDatabaseStepIsRetriedUntilItWorks(CapturedOutput output) {
        LocalDate day = anUnusedDay();
        UUID eventId = UUID.randomUUID();
        int failures = 12;
        Stubber failingThenWorking = doThrow(new IllegalStateException("database is down"));
        for (int i = 1; i < failures; i++) {
            failingThenWorking = failingThenWorking.doThrow(new IllegalStateException("database is down"));
        }
        failingThenWorking.doCallRealMethod().when(dailyVolumeRepository).add(any(), any(), anyLong());

        send(UUID.randomUUID().toString(), eventId, transferJson(day + "T10:00:00Z", 700));

        await("the event is counted after the failures").atMost(LONGEST_WAIT).until(() -> isProcessed(eventId));
        assertThat(totalOn(day)).isEqualTo(700);
        verify(dailyVolumeRepository, times(failures + 1)).add(any(), any(), anyLong());
        assertThat(output.getAll()).containsPattern("ERROR.*Attempt 1 failed[^\\n]*the partition waits")
                .contains("java.lang.IllegalStateException: database is down");
    }

    private static Money sar(long minorUnits) {
        return new Money(minorUnits, SAR);
    }

    private void publishEverythingAndWaitUntilConsumed() {
        drainTheRelay();
        await("the reporting group has consumed every record of the topic").atMost(LONGEST_WAIT)
                .until(this::reportingGroupHasNoLag);
    }

    private void drainTheRelay() {
        for (int calls = 0; calls < MOST_CALLS_A_DRAIN_MAKES; calls++) {
            if (relay.publishOneBatch() == 0) {
                return;
            }
        }
        throw new IllegalStateException("The relay still found rows after " + MOST_CALLS_A_DRAIN_MAKES + " calls");
    }

    private boolean reportingGroupHasNoLag() throws Exception {
        Properties config = new Properties();
        config.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, TestKafka.bootstrapServers());
        try (Admin admin = Admin.create(config)) {
            Map<TopicPartition, OffsetAndMetadata> committed = admin.listConsumerGroupOffsets("reporting")
                    .partitionsToOffsetAndMetadata().get();
            Map<TopicPartition, OffsetSpec> latest = new HashMap<>();
            admin.describeTopics(List.of(TOPIC)).allTopicNames().get().get(TOPIC).partitions()
                    .forEach(partition -> latest.put(new TopicPartition(TOPIC, partition.partition()),
                            OffsetSpec.latest()));
            return admin.listOffsets(latest).all().get().entrySet().stream().allMatch(end -> {
                OffsetAndMetadata offset = committed.get(end.getKey());
                long consumed = offset == null ? 0 : offset.offset();
                return consumed >= end.getValue().offset();
            });
        }
    }

    private void send(String key, UUID eventId, String payload) {
        ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, key, payload);
        record.headers().add("event_id", eventId.toString().getBytes(StandardCharsets.UTF_8));
        try {
            kafka.send(record).get(LONGEST_WAIT.toSeconds(), TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("Sending the test record failed", e);
        }
    }

    private static String transferJson(String createdAt, long amount) {
        return """
                {"transactionId":"%s","type":"TRANSFER","createdAt":"%s","entries":[
                {"accountId":"%s","amount":%d,"currency":"SAR"},
                {"accountId":"%s","amount":%d,"currency":"SAR"}]}"""
                .formatted(UUID.randomUUID(), createdAt, UUID.randomUUID(), -amount, UUID.randomUUID(), amount);
    }

    private LocalDate anUnusedDay() {
        LocalDate day;
        do {
            day = LocalDate.of(1990, 1, 1).plusDays(ThreadLocalRandom.current().nextInt(365));
        } while (totalOn(day) > 0);
        return day;
    }

    private long totalOn(LocalDate day) {
        return jdbc.sql("select coalesce(sum(total), 0) from daily_volume where currency = 'SAR' and day = ?")
                .param(day).query(Long.class).single();
    }

    private long sarTotalSinceTheTestStarted() {
        return jdbc.sql("select coalesce(sum(total), 0) from daily_volume where currency = 'SAR' and day >= ?")
                .param(dayTheTestStarted).query(Long.class).single();
    }

    private UUID eventIdOf(UUID transactionId) {
        return jdbc.sql("select event_id from outbox_event where topic = ? and aggregate_id = ?")
                .params(TOPIC, transactionId.toString()).query(UUID.class).single();
    }

    private boolean isPublished(UUID eventId) {
        return jdbc.sql("select published_at is not null from outbox_event where event_id = ?")
                .param(eventId).query(Boolean.class).single();
    }

    private boolean isProcessed(UUID eventId) {
        return jdbc.sql("select count(*) from processed_event where event_id = ?")
                .param(eventId).query(Long.class).single() == 1;
    }

    private List<ConsumerRecord<String, String>> recordsWithKey(UUID transactionId) {
        return TestKafka.recordsWithKeys(TOPIC, Set.of(transactionId.toString()), LONGEST_WAIT);
    }
}
