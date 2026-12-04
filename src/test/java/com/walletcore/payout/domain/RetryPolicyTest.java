package com.walletcore.payout.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.DoubleRange;
import net.jqwik.api.constraints.IntRange;

class RetryPolicyTest {

    private static final Duration BASE_DELAY = Duration.ofSeconds(2);
    private static final Duration MAX_DELAY = Duration.ofMinutes(5);
    private static final RetryPolicy POLICY = new RetryPolicy(5, BASE_DELAY, MAX_DELAY, 0.2);

    @Test
    void theFirstDelayIsTheBaseDelay() {
        assertThat(POLICY.delayAfter(1, 0.0)).isEqualTo(Duration.ofSeconds(2));
    }

    @Test
    void theDelayDoublesWithEveryAttempt() {
        assertThat(POLICY.delayAfter(3, 0.0)).isEqualTo(Duration.ofSeconds(8));
    }

    @Test
    void fullJitterAddsTheJitterRatioOfTheDelay() {
        assertThat(POLICY.delayAfter(3, 1.0)).isEqualTo(Duration.ofMillis(9_600));
    }

    @Test
    void theDelayStopsGrowingAtTheMaximum() {
        assertThat(POLICY.delayAfter(20, 0.0)).isEqualTo(MAX_DELAY);
    }

    @Test
    void anAbsurdAttemptCountDoesNotOverflow() {
        assertThat(POLICY.delayAfter(Integer.MAX_VALUE, 1.0)).isEqualTo(Duration.ofMinutes(6));
    }

    @Test
    void jitterIsTruncatedToWholeMilliseconds() {
        assertThat(POLICY.delayAfter(1, 0.9999)).isEqualTo(Duration.ofMillis(2_399));
    }

    @Test
    void theFirstAttemptCountWhereAShiftWouldWrapStillGivesTheMaximum() {
        assertThat(POLICY.delayAfter(65, 0.0)).isEqualTo(MAX_DELAY);
    }

    @Test
    void anAttemptCountBelowOneIsRejected() {
        assertThatThrownBy(() -> POLICY.delayAfter(0, 0.0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> POLICY.delayAfter(-1, 0.0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aRandomShareOutsideZeroToOneIsRejected() {
        assertThatThrownBy(() -> POLICY.delayAfter(1, -0.1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> POLICY.delayAfter(1, 1.1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> POLICY.delayAfter(1, Double.NaN)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anInvalidPolicyIsRejected() {
        assertThatThrownBy(() -> new RetryPolicy(0, BASE_DELAY, MAX_DELAY, 0.2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryPolicy(5, Duration.ZERO, MAX_DELAY, 0.2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryPolicy(5, Duration.ofMillis(1).minusNanos(1), MAX_DELAY, 0.2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryPolicy(5, MAX_DELAY, BASE_DELAY, 0.2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryPolicy(5, BASE_DELAY, MAX_DELAY, -0.1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryPolicy(5, BASE_DELAY, MAX_DELAY, 1.1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryPolicy(5, BASE_DELAY, MAX_DELAY, Double.POSITIVE_INFINITY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryPolicy(5, BASE_DELAY, MAX_DELAY, Double.NaN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryPolicy(5, null, MAX_DELAY, 0.2)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new RetryPolicy(5, BASE_DELAY, null, 0.2)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void anAttemptIsAllowedOnlyBelowTheMaximum() {
        assertThat(POLICY.allowsAttemptAfter(4)).isTrue();
        assertThat(POLICY.allowsAttemptAfter(5)).isFalse();
    }

    @Property
    void theDelayStaysBetweenTheCappedBackoffAndItsJitterCeiling(@ForAll @IntRange(min = 1, max = 1000) int attempts,
            @ForAll @DoubleRange(min = 0.0, max = 1.0) double random) {
        long cappedBackoffMillis = attempts > 20
                ? MAX_DELAY.toMillis()
                : Math.min(BASE_DELAY.toMillis() << (attempts - 1), MAX_DELAY.toMillis());

        long delayMillis = POLICY.delayAfter(attempts, random).toMillis();

        assertThat(delayMillis).isBetween(cappedBackoffMillis, cappedBackoffMillis * 6 / 5);
    }
}
