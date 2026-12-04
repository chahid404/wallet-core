package com.walletcore.reporting.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.walletcore.TestPostgres;
import com.walletcore.ledger.domain.Money;
import com.walletcore.reporting.domain.MalformedEventException;
import com.walletcore.wallet.application.Wallets;

@SpringBootTest
@Import(TestPostgres.Config.class)
class DailyVolumeProjectionTest {

    @Autowired
    DailyVolumeProjection projection;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    Wallets wallets;

    @Test
    void aTransferAddsItsCreditedAmountToTheDay() {
        LocalDate day = anUnusedDay();

        projection.apply(transfer(day + "T10:00:00Z", 700, "SAR"), UUID.randomUUID().toString());

        assertThat(totalOn(day)).isEqualTo(700);
    }

    @Test
    void theSameEventAppliedTwiceCountsOnce() {
        LocalDate day = anUnusedDay();
        String eventId = UUID.randomUUID().toString();

        projection.apply(transfer(day + "T10:00:00Z", 700, "SAR"), eventId);
        projection.apply(transfer(day + "T10:00:00Z", 700, "SAR"), eventId);

        assertThat(totalOn(day)).isEqualTo(700);
        assertThat(processedCount(eventId)).isEqualTo(1);
    }

    @Test
    void twoEventsOfOneDayAddUp() {
        LocalDate day = anUnusedDay();

        projection.apply(transfer(day + "T08:00:00Z", 700, "SAR"), UUID.randomUUID().toString());
        projection.apply(transfer(day + "T20:00:00Z", 300, "SAR"), UUID.randomUUID().toString());

        assertThat(totalOn(day)).isEqualTo(1000);
    }

    @Test
    void aTopUpIsNotCounted() {
        LocalDate day = anUnusedDay();
        String eventId = UUID.randomUUID().toString();

        projection.apply(payload("TOP_UP", day + "T10:00:00Z", 700, "SAR", ""), eventId);

        assertThat(hasRows(day)).isFalse();
        assertThat(processedCount(eventId)).isEqualTo(1);
    }

    @Test
    void theDayIsTheUtcDate() {
        LocalDate day = LocalDate.of(1990, 3, 4);
        jdbc.sql("delete from daily_volume where day in (?, ?)").params(day, day.plusDays(1)).update();

        projection.apply(transfer("1990-03-04T23:30:00Z", 700, "SAR"), UUID.randomUUID().toString());

        assertThat(totalOn(day)).isEqualTo(700);
        assertThat(hasRows(day.plusDays(1))).isFalse();
    }

    @Test
    void unknownJsonFieldsAreIgnored() {
        LocalDate day = anUnusedDay();

        projection.apply(payload("TRANSFER", day + "T10:00:00Z", 700, "SAR", ",\"somethingNew\":{\"a\":1}"),
                UUID.randomUUID().toString());

        assertThat(totalOn(day)).isEqualTo(700);
    }

    @Test
    void aFailureAfterTheMarkerRollsTheMarkerBack() {
        LocalDate day = anUnusedDay();
        String eventId = UUID.randomUUID().toString();

        assertThatThrownBy(() -> projection.apply(transfer(day + "T10:00:00Z", 700, "SARX"), eventId))
                .isInstanceOf(RuntimeException.class);

        assertThat(processedCount(eventId)).isZero();
    }

    @Test
    void aBrokenPayloadIsMalformedAndLeavesNoMarker() {
        String eventId = UUID.randomUUID().toString();

        assertThatThrownBy(() -> projection.apply("{not json", eventId)).isInstanceOf(MalformedEventException.class);

        assertThat(processedCount(eventId)).isZero();
    }

    @Test
    void aPayloadWithoutCreatedAtIsMalformedAndLeavesNoMarker() {
        String eventId = UUID.randomUUID().toString();

        assertThatThrownBy(() -> projection.apply("{\"type\":\"TRANSFER\",\"entries\":[]}", eventId))
                .isInstanceOf(MalformedEventException.class);

        assertThat(processedCount(eventId)).isZero();
    }

    @Test
    void aNullEntryIsMalformedAndLeavesNoMarker() {
        String eventId = UUID.randomUUID().toString();

        assertThatThrownBy(() -> projection.apply(
                "{\"type\":\"TRANSFER\",\"createdAt\":\"1990-01-01T10:00:00Z\",\"entries\":[null]}", eventId))
                .isInstanceOf(MalformedEventException.class);

        assertThat(processedCount(eventId)).isZero();
    }

    @Test
    void anEventIdThatIsNotAUuidIsMalformed() {
        assertThatThrownBy(() -> projection.apply(transfer("1990-01-01T10:00:00Z", 700, "SAR"), "not-a-uuid"))
                .isInstanceOf(MalformedEventException.class);
    }

    @Test
    void aMissingEventIdIsMalformed() {
        assertThatThrownBy(() -> projection.apply(transfer("1990-01-01T10:00:00Z", 700, "SAR"), null))
                .isInstanceOf(MalformedEventException.class);
    }

    @Test
    void theEventTheLedgerWritesForATransferIsReadByTheProjection() {
        Currency sar = Currency.getInstance("SAR");
        UUID source = wallets.create("projection-a", sar).wallet().id();
        UUID destination = wallets.create("projection-b", sar).wallet().id();
        wallets.topUp(source, new Money(300, sar));
        UUID transactionId = wallets.transfer(source, destination, new Money(300, sar));
        String eventId = jdbc.sql("select event_id::text from outbox_event where topic = 'ledger.transaction.posted' and aggregate_id = ?")
                .param(transactionId.toString()).query(String.class).single();
        String payload = jdbc.sql("select payload::text from outbox_event where event_id = ?::uuid")
                .param(eventId).query(String.class).single();
        LocalDate day = jdbc.sql("select ((payload->>'createdAt')::timestamptz at time zone 'utc')::date from outbox_event where event_id = ?::uuid")
                .param(eventId).query((rs, n) -> rs.getObject(1, LocalDate.class)).single();
        long before = totalOn(day);

        projection.apply(payload, eventId);

        assertThat(totalOn(day)).isEqualTo(before + 300);
    }

    private LocalDate anUnusedDay() {
        LocalDate day;
        do {
            day = LocalDate.of(1990, 1, 1).plusDays(ThreadLocalRandom.current().nextInt(365));
        } while (hasRows(day));
        return day;
    }

    private boolean hasRows(LocalDate day) {
        return jdbc.sql("select count(*) from daily_volume where day = ?").param(day).query(Long.class).single() > 0;
    }

    private static String transfer(String createdAt, long amount, String currency) {
        return payload("TRANSFER", createdAt, amount, currency, "");
    }

    private static String payload(String type, String createdAt, long amount, String currency, String extraFields) {
        return """
                {"transactionId":"%s","type":"%s","createdAt":"%s","entries":[
                {"accountId":"%s","amount":%d,"currency":"%s"},
                {"accountId":"%s","amount":%d,"currency":"%s"}]%s}"""
                .formatted(UUID.randomUUID(), type, createdAt,
                        UUID.randomUUID(), -amount, currency, UUID.randomUUID(), amount, currency, extraFields);
    }

    private long totalOn(LocalDate day) {
        List<Long> totals = jdbc.sql("select total from daily_volume where day = ? and currency = 'SAR'")
                .param(day).query(Long.class).list();
        return totals.isEmpty() ? 0 : totals.get(0);
    }

    private long processedCount(String eventId) {
        return jdbc.sql("select count(*) from processed_event where event_id = ?")
                .param(UUID.fromString(eventId)).query(Long.class).single();
    }
}
