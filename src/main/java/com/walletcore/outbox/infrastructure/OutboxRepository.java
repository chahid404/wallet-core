package com.walletcore.outbox.infrastructure;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.walletcore.outbox.domain.OutboxEvent;

@Repository
public class OutboxRepository {

    private final JdbcClient jdbc;

    public OutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(UUID eventId, String topic, String aggregateId, String payloadJson, String correlationId) {
        jdbc.sql("""
                insert into outbox_event (event_id, topic, aggregate_id, payload, correlation_id)
                values (?, ?, ?, ?::jsonb, ?)""")
                .params(eventId, topic, aggregateId, payloadJson, correlationId).update();
    }

    public List<OutboxEvent> findUnpublishedForUpdateSkippingLocked(int limit) {
        return jdbc.sql("""
                select id, event_id, topic, aggregate_id, payload::text as payload, correlation_id
                from outbox_event where published_at is null order by id limit ? for update skip locked""")
                .param(limit)
                .query((rs, n) -> new OutboxEvent(rs.getLong("id"), rs.getObject("event_id", UUID.class),
                        rs.getString("topic"), rs.getString("aggregate_id"), rs.getString("payload"),
                        rs.getString("correlation_id")))
                .list();
    }

    public void markPublished(List<Long> ids) {
        jdbc.sql("update outbox_event set published_at = now() where id = any(?)")
                .param(ids.toArray(Long[]::new)).update();
    }

    public long countUnpublished() {
        return jdbc.sql("select count(*) from outbox_event where published_at is null").query(Long.class).single();
    }
}
