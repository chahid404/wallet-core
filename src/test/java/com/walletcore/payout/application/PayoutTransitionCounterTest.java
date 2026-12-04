package com.walletcore.payout.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.walletcore.TestPostgres;
import com.walletcore.payout.domain.PayoutStatus;

import io.micrometer.core.instrument.MeterRegistry;

@SpringBootTest
@Import(TestPostgres.Config.class)
class PayoutTransitionCounterTest {

    @Autowired
    PayoutTransitionCounter counter;

    @Autowired
    MeterRegistry meters;

    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    void aCommittedTransitionIsCountedOnce() {
        double before = settledCount();
        double[] countInsideTheTransaction = new double[1];

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            counter.countAfterCommit(PayoutStatus.SETTLED);
            countInsideTheTransaction[0] = settledCount();
        });

        assertThat(countInsideTheTransaction[0] - before).isZero();
        assertThat(settledCount() - before).isEqualTo(1.0);
    }

    @Test
    void aRolledBackTransitionIsNotCounted() {
        double before = settledCount();

        assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            counter.countAfterCommit(PayoutStatus.SETTLED);
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(settledCount() - before).isZero();
    }

    @Test
    void countingOutsideATransactionIsRefused() {
        assertThatThrownBy(() -> counter.countAfterCommit(PayoutStatus.SETTLED))
                .isInstanceOf(IllegalStateException.class);
    }

    private double settledCount() {
        return meters.counter("payout.transitions", "status", PayoutStatus.SETTLED.name()).count();
    }
}
