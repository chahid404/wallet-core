package com.walletcore.payout.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

import com.walletcore.ledger.domain.Money;

public record Payout(UUID id, UUID walletId, Money amount, String destination, PayoutStatus status,
                     int attempts, Instant nextActionAt, PayoutFailureReason failureReason,
                     Instant createdAt, Instant updatedAt) {

    public static final int MAX_DESTINATION_LENGTH = 64;
    public static final String DESTINATION_REGEX = "(?=.*[\\x21-\\x7E])[\\x20-\\x7E]{1," + MAX_DESTINATION_LENGTH + "}";
    private static final Pattern DESTINATION_PATTERN = Pattern.compile(DESTINATION_REGEX);

    public Payout {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(walletId, "walletId");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(destination, "destination");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(updatedAt, "updatedAt");
        if (amount.minorUnits() <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero");
        }
        if (attempts < 0) {
            throw new IllegalArgumentException("Attempts must not be negative");
        }
        if (!DESTINATION_PATTERN.matcher(destination).matches()) {
            throw new IllegalArgumentException("Destination must be 1 to " + MAX_DESTINATION_LENGTH
                    + " printable ASCII characters and not blank");
        }
        if ((failureReason != null) != (status == PayoutStatus.FAILED)) {
            throw new IllegalArgumentException("Only a failed payout has a failure reason");
        }
        if ((nextActionAt != null) != isWaitingForAnAction(status)) {
            throw new IllegalArgumentException("Only a requested or processing payout has a next action");
        }
    }

    public static Payout request(UUID id, UUID walletId, Money amount, String destination, Instant now) {
        return new Payout(id, walletId, amount, destination, PayoutStatus.REQUESTED, 0, now, null, now, now);
    }

    public Payout claim(Instant now, Instant nextCheckAt) {
        requireMoveTo(PayoutStatus.PROCESSING);
        return new Payout(id, walletId, amount, destination, PayoutStatus.PROCESSING, attempts + 1,
                nextCheckAt, null, createdAt, now);
    }

    public Payout settle(Instant now) {
        requireMoveTo(PayoutStatus.SETTLED);
        return new Payout(id, walletId, amount, destination, PayoutStatus.SETTLED, attempts,
                null, null, createdAt, now);
    }

    public Payout fail(PayoutFailureReason reason, Instant now) {
        requireMoveTo(PayoutStatus.FAILED);
        return new Payout(id, walletId, amount, destination, PayoutStatus.FAILED, attempts,
                null, reason, createdAt, now);
    }

    public Payout retryAt(Instant nextAttemptAt, Instant now) {
        requireMoveTo(PayoutStatus.REQUESTED);
        return new Payout(id, walletId, amount, destination, PayoutStatus.REQUESTED, attempts,
                nextAttemptAt, null, createdAt, now);
    }

    public Payout checkAgainAt(Instant nextCheckAt) {
        if (status != PayoutStatus.PROCESSING) {
            throw new PayoutStateConflictException(id, status);
        }
        return new Payout(id, walletId, amount, destination, status, attempts,
                nextCheckAt, null, createdAt, updatedAt);
    }

    public Payout reverse(Instant now) {
        requireMoveTo(PayoutStatus.REVERSED);
        return new Payout(id, walletId, amount, destination, PayoutStatus.REVERSED, attempts,
                null, null, createdAt, now);
    }

    private void requireMoveTo(PayoutStatus target) {
        if (!status.canMoveTo(target)) {
            throw new PayoutStateConflictException(id, status);
        }
    }

    private static boolean isWaitingForAnAction(PayoutStatus status) {
        return status == PayoutStatus.REQUESTED || status == PayoutStatus.PROCESSING;
    }
}
