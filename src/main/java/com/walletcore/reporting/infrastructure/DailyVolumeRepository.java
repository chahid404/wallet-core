package com.walletcore.reporting.infrastructure;

import java.time.LocalDate;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class DailyVolumeRepository {

    private final JdbcClient jdbc;

    public DailyVolumeRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean markProcessed(UUID eventId) {
        return jdbc.sql("insert into processed_event (event_id) values (?) on conflict do nothing")
                .param(eventId).update() == 1;
    }

    public void add(LocalDate day, String currency, long amount) {
        jdbc.sql("""
                insert into daily_volume (day, currency, total) values (?, ?, ?)
                on conflict (day, currency) do update set total = daily_volume.total + excluded.total""")
                .params(day, currency, amount).update();
    }
}
