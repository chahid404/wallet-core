package com.walletcore.payout.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Currency;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.walletcore.TestPostgres;
import com.walletcore.ledger.domain.Money;
import com.walletcore.payout.domain.Payout;
import com.walletcore.payout.domain.PayoutStatus;
import com.walletcore.payout.domain.PayoutStatusChanged;

import io.micrometer.core.instrument.MeterRegistry;

@SpringBootTest
@Import(TestPostgres.Config.class)
class PayoutTransitionsTest {

    @Autowired
    PayoutTransitions transitions;

    @Autowired
    MeterRegistry meters;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Autowired
    JdbcClient jdbc;

    @Test
    void aCommittedTransitionIsCountedOnce() {
        double before = settledCount();
        double[] countInsideTheTransaction = new double[1];

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            transitions.record(PayoutStatus.PROCESSING, settledPayout());
            countInsideTheTransaction[0] = settledCount();
        });

        assertThat(countInsideTheTransaction[0] - before).isZero();
        assertThat(settledCount() - before).isEqualTo(1.0);
    }

    @Test
    void aRolledBackTransitionIsNotCounted() {
        double before = settledCount();

        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            transitions.record(PayoutStatus.PROCESSING, settledPayout());
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(settledCount() - before).isZero();
    }

    @Test
    void aRolledBackTransitionLeavesNoEvent() {
        Payout payout = settledPayout();

        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            transitions.record(PayoutStatus.PROCESSING, payout);
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(eventsOf(payout)).isZero();
    }

    @Test
    void aCommittedTransitionLeavesOneEvent() {
        Payout payout = settledPayout();

        new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> transitions.record(PayoutStatus.PROCESSING, payout));

        assertThat(eventsOf(payout)).isEqualTo(1);
    }

    @Test
    void theEventIsVisibleInsideItsTransactionBeforeTheCommit() {
        Payout payout = settledPayout();
        long[] eventsInsideTheTransaction = new long[1];

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            transitions.record(PayoutStatus.PROCESSING, payout);
            eventsInsideTheTransaction[0] = eventsOf(payout);
        });

        assertThat(eventsInsideTheTransaction[0]).isEqualTo(1);
        assertThat(eventsOf(payout)).isEqualTo(1);
    }

    @Test
    void recordingOutsideATransactionIsRefused() {
        assertThatThrownBy(() -> transitions.record(PayoutStatus.PROCESSING, settledPayout()))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    private long eventsOf(Payout payout) {
        return jdbc.sql("select count(*) from outbox_event where topic = ? and aggregate_id = ?")
                .params(PayoutStatusChanged.TOPIC, payout.id().toString()).query(Long.class).single();
    }

    private static Payout settledPayout() {
        Instant now = Instant.now();
        return Payout.request(UUID.randomUUID(), UUID.randomUUID(), new Money(100, Currency.getInstance("SAR")),
                "IBAN-1", now).claim(now, now).settle(now);
    }

    private double settledCount() {
        return meters.counter("payout.transitions", "status", PayoutStatus.SETTLED.name()).count();
    }
}
