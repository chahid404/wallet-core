package com.walletcore.payout.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;

import org.junit.jupiter.api.Test;

class PayoutProcessorSettingsTest {

    @Test
    void aReconciliationThresholdThatIsNotPositiveIsRejected() {
        assertThatThrownBy(() -> processorWithThreshold(Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("reconciliation-threshold");
        assertThatThrownBy(() -> processorWithThreshold(Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("reconciliation-threshold");
    }

    private static PayoutProcessor processorWithThreshold(Duration threshold) {
        return new PayoutProcessor(null, null, null, null, Clock.systemUTC(), null, null, threshold, 5,
                Duration.ofSeconds(2), Duration.ofMinutes(5), 0.2);
    }
}
