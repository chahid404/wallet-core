package com.walletcore.outbox.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.walletcore.TestPostgres;

@SpringBootTest
@Import(TestPostgres.Config.class)
class OutboxTest {

    private static final String TOPIC = "outbox.test.append";

    private record Greeting(String text, long count) {
    }

    @Autowired
    Outbox outbox;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ObjectMapper objectMapper;

    @Test
    void appendWritesOneUnpublishedRow() throws Exception {
        String aggregateId = UUID.randomUUID().toString();
        Greeting greeting = new Greeting("hello", 7);

        tx.executeWithoutResult(s -> outbox.append(TOPIC, aggregateId, greeting));

        assertThat(rowsOf(aggregateId)).hasSize(1).first().satisfies(row -> {
            assertThat(row.topic()).isEqualTo(TOPIC);
            assertThat(row.eventId()).isNotNull();
            assertThat(row.publishedAt()).isNull();
            assertThat(objectMapper.readTree(row.payload())).isEqualTo(objectMapper.readTree("{\"text\":\"hello\",\"count\":7}"));
        });
    }

    @Test
    void appendNeedsARunningTransaction() {
        String aggregateId = UUID.randomUUID().toString();

        assertThatThrownBy(() -> outbox.append(TOPIC, aggregateId, new Greeting("hello", 1)))
                .isInstanceOf(IllegalTransactionStateException.class);

        assertThat(rowsOf(aggregateId)).isEmpty();
    }

    @Test
    void theEventDisappearsWhenTheTransactionRollsBack() {
        String aggregateId = UUID.randomUUID().toString();

        tx.executeWithoutResult(s -> {
            outbox.append(TOPIC, aggregateId, new Greeting("hello", 1));
            s.setRollbackOnly();
        });

        assertThat(rowsOf(aggregateId)).isEmpty();
    }

    @Test
    void theCorrelationIdComesFromTheLoggingContext() {
        String withContext = UUID.randomUUID().toString();
        String withoutContext = UUID.randomUUID().toString();

        MDC.put("correlationId", "abc");
        try {
            tx.executeWithoutResult(s -> outbox.append(TOPIC, withContext, new Greeting("hello", 1)));
        } finally {
            MDC.clear();
        }
        tx.executeWithoutResult(s -> outbox.append(TOPIC, withoutContext, new Greeting("hello", 2)));

        assertThat(rowsOf(withContext)).extracting(Row::correlationId).containsExactly("abc");
        assertThat(rowsOf(withoutContext)).extracting(Row::correlationId).containsExactly((String) null);
    }

    @Test
    void twoAppendsGetDifferentEventIds() {
        String aggregateId = UUID.randomUUID().toString();

        tx.executeWithoutResult(s -> {
            outbox.append(TOPIC, aggregateId, new Greeting("hello", 1));
            outbox.append(TOPIC, aggregateId, new Greeting("hello", 1));
        });

        assertThat(rowsOf(aggregateId)).extracting(Row::eventId).doesNotHaveDuplicates().hasSize(2);
    }

    private record Row(String topic, UUID eventId, String payload, String correlationId, Object publishedAt) {
    }

    private List<Row> rowsOf(String aggregateId) {
        return jdbc.sql("""
                select topic, event_id, payload::text as payload, correlation_id, published_at
                from outbox_event where aggregate_id = ? order by id""")
                .param(aggregateId)
                .query((rs, n) -> new Row(rs.getString("topic"), rs.getObject("event_id", UUID.class),
                        rs.getString("payload"), rs.getString("correlation_id"), rs.getObject("published_at")))
                .list();
    }
}
