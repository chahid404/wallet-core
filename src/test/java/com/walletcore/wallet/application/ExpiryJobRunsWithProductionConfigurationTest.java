package com.walletcore.wallet.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.walletcore.TestPostgres;

@SpringBootTest(properties = {"spring.config.location=classpath:/application.yaml", "payouts.jobs-enabled=false",
        "outbox.relay-enabled=false", "reporting.consumer-enabled=false", "spring.kafka.admin.auto-create=false"})
@Import(TestPostgres.Config.class)
class ExpiryJobRunsWithProductionConfigurationTest {

    private static final long SCHEDULER_TIMEOUT_MILLIS = 10_000;
    private static final AtomicReference<String> TRANSACTION_NAME = new AtomicReference<>();

    @TestConfiguration(proxyBeanMethods = false)
    static class RecordingHoldsConfig {

        @Bean
        @Primary
        Holds holdsRecordingTheTransactionStateOfItsCaller() {
            return mock(Holds.class, invocation -> {
                TRANSACTION_NAME.compareAndSet(null, String.valueOf(
                        TransactionSynchronizationManager.getCurrentTransactionName()));
                return false;
            });
        }
    }

    @Autowired
    Holds holds;

    @Test
    void withTheProductionConfigurationTheJobRunsEachExpiryOutsideAnyTransaction() {
        verify(holds, timeout(SCHEDULER_TIMEOUT_MILLIS)).expireOneDueHold();

        assertThat(TRANSACTION_NAME.get()).endsWith("Holds.expireOneDueHold");
    }
}
