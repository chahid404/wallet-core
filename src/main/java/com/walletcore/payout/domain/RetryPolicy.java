package com.walletcore.payout.domain;

import java.time.Duration;
import java.util.Objects;

public record RetryPolicy(int maxAttempts, Duration baseDelay, Duration maxDelay, double jitterRatio) {

    private static final int LONGEST_SAFE_SHIFT = 62;

    public RetryPolicy {
        Objects.requireNonNull(baseDelay, "baseDelay");
        Objects.requireNonNull(maxDelay, "maxDelay");
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("Max attempts must be at least 1");
        }
        if (baseDelay.toMillis() < 1 || maxDelay.compareTo(baseDelay) < 0) {
            throw new IllegalArgumentException("Delays must satisfy 1 ms <= base <= max");
        }
        if (!(jitterRatio >= 0 && jitterRatio <= 1)) {
            throw new IllegalArgumentException("Jitter ratio must be between 0 and 1");
        }
    }

    public boolean allowsAttemptAfter(int attemptsMade) {
        return attemptsMade < maxAttempts;
    }

    public Duration delayAfter(int attemptsMade, double randomBetweenZeroAndOne) {
        if (attemptsMade < 1) {
            throw new IllegalArgumentException("Attempts made must be at least 1");
        }
        if (!(randomBetweenZeroAndOne >= 0 && randomBetweenZeroAndOne <= 1)) {
            throw new IllegalArgumentException("The random share must be between 0 and 1");
        }
        long delayMillis = cappedExponentialMillis(attemptsMade);
        return Duration.ofMillis(delayMillis + (long) (delayMillis * jitterRatio * randomBetweenZeroAndOne));
    }

    private long cappedExponentialMillis(int attemptsMade) {
        int shift = attemptsMade - 1;
        long baseMillis = baseDelay.toMillis();
        long maxMillis = maxDelay.toMillis();
        boolean stillBelowTheCap = shift <= LONGEST_SAFE_SHIFT && baseMillis <= maxMillis >> shift;
        return stillBelowTheCap ? baseMillis << shift : maxMillis;
    }
}
