package com.walletcore.payout.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.walletcore.TestPostgres;

@SpringBootTest(properties = {"spring.config.location=classpath:/application.yaml", "holds.expiry-enabled=false",
        "outbox.relay-enabled=false", "reporting.consumer-enabled=false", "spring.kafka.admin.auto-create=false"})
@Import(TestPostgres.Config.class)
class PayoutJobsRunWithProductionConfigurationTest {

    private static final long SCHEDULER_TIMEOUT_MILLIS = 10_000;
    private static final long LONGEST_BLOCK_SECONDS = 30;
    private static final CountDownLatch RECONCILIATION_RELEASED = new CountDownLatch(1);
    private static final AtomicBoolean A_CALL_HAD_A_TRANSACTION = new AtomicBoolean();

    @TestConfiguration(proxyBeanMethods = false)
    static class RecordingProcessorConfig {

        @Bean
        @Primary
        PayoutProcessor processorRecordingTheTransactionStateOfItsCaller() {
            return mock(PayoutProcessor.class, invocation -> {
                if (TransactionSynchronizationManager.isActualTransactionActive()) {
                    A_CALL_HAD_A_TRANSACTION.set(true);
                }
                if (invocation.getMethod().getName().equals("reconcileOneStuckPayout")) {
                    RECONCILIATION_RELEASED.await(LONGEST_BLOCK_SECONDS, TimeUnit.SECONDS);
                }
                return false;
            });
        }
    }

    @Autowired
    PayoutProcessor processor;

    @Test
    void bothJobsRunOutsideAnyTransactionAndABlockedReconciliationDoesNotStopTheWorker() {
        try {
            verify(processor, timeout(SCHEDULER_TIMEOUT_MILLIS)).reconcileOneStuckPayout();
            verify(processor, timeout(SCHEDULER_TIMEOUT_MILLIS).atLeast(2)).processOneDuePayout();
        } finally {
            RECONCILIATION_RELEASED.countDown();
        }

        assertThat(A_CALL_HAD_A_TRANSACTION).isFalse();
    }
}
