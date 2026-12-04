package com.walletcore.outbox.infrastructure;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.walletcore.TestPostgres;

@SpringBootTest
@Import(TestPostgres.Config.class)
class OutboxSchemaTest {

    @Autowired
    JdbcClient jdbc;

    @Test
    void rejectsADuplicateEventId() {
        UUID eventId = UUID.randomUUID();
        insert(eventId, "{}");

        assertThatThrownBy(() -> insert(eventId, "{}"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void rejectsANullPayload() {
        assertThatThrownBy(() -> insert(UUID.randomUUID(), null))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private void insert(UUID eventId, String payloadJson) {
        jdbc.sql("insert into outbox_event (event_id, topic, aggregate_id, payload) values (?, ?, ?, ?::jsonb)")
                .params(eventId, "outbox.test.schema", UUID.randomUUID().toString(), payloadJson)
                .update();
    }
}
