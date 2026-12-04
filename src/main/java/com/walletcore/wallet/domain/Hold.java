package com.walletcore.wallet.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import com.walletcore.ledger.domain.Money;

public record Hold(UUID id, UUID walletId, Money amount, Money capturedAmount,
                   HoldStatus status, Instant expiresAt, Instant createdAt, Instant updatedAt) {

    public Hold {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(walletId, "walletId");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(capturedAmount, "capturedAmount");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(updatedAt, "updatedAt");
        requirePositive(amount);
        if (!amount.currency().equals(capturedAmount.currency())) {
            throw new IllegalArgumentException("Captured amount must be in the currency of the hold");
        }
        if (capturedAmount.minorUnits() < 0 || capturedAmount.minorUnits() > amount.minorUnits()) {
            throw new IllegalArgumentException("Captured amount must be between zero and the hold amount");
        }
        if ((status == HoldStatus.CAPTURED) != (capturedAmount.minorUnits() > 0)) {
            throw new IllegalArgumentException("Only a captured hold has a captured amount");
        }
        if (!expiresAt.isAfter(createdAt)) {
            throw new IllegalArgumentException("A hold must expire after it is created");
        }
    }

    public static Hold authorize(UUID id, UUID walletId, Money amount, Instant now, Duration ttl) {
        if (ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("Hold ttl must be greater than zero");
        }
        requirePositive(amount);
        return new Hold(id, walletId, amount, new Money(0, amount.currency()),
                HoldStatus.AUTHORIZED, now.plus(ttl), now, now);
    }

    public Hold capture(Money captured, Instant now) {
        if (status != HoldStatus.AUTHORIZED || !now.isBefore(expiresAt)) {
            throw new HoldStateConflictException(id, status);
        }
        requirePositive(captured);
        if (captured.minorUnits() > amount.minorUnits()) {
            throw new CaptureExceedsHoldException(id);
        }
        return new Hold(id, walletId, amount, captured, HoldStatus.CAPTURED, expiresAt, createdAt, now);
    }

    public Hold release(Instant now) {
        if (status != HoldStatus.AUTHORIZED) {
            throw new HoldStateConflictException(id, status);
        }
        return withStatus(HoldStatus.RELEASED, now);
    }

    public Hold expire(Instant now) {
        if (status != HoldStatus.AUTHORIZED || now.isBefore(expiresAt)) {
            throw new HoldStateConflictException(id, status);
        }
        return withStatus(HoldStatus.EXPIRED, now);
    }

    public Money remainderAfterCapture() {
        return amount.plus(capturedAmount.negate());
    }

    private Hold withStatus(HoldStatus newStatus, Instant now) {
        return new Hold(id, walletId, amount, capturedAmount, newStatus, expiresAt, createdAt, now);
    }

    private static void requirePositive(Money amount) {
        if (amount.minorUnits() <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero");
        }
    }
}
