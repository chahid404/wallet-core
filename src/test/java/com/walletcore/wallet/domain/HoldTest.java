package com.walletcore.wallet.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.Currency;
import java.util.UUID;
import java.util.function.BiFunction;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.walletcore.ledger.domain.Money;

class HoldTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final Instant NOW = Instant.parse("2026-12-04T10:00:00Z");
    private static final Duration TTL = Duration.ofDays(7);
    private static final Instant EXPIRES_AT = NOW.plus(TTL);

    @Test
    void authorizeStartsAuthorizedWithZeroCaptureAndExpiry() {
        Hold hold = authorized(100);

        assertThat(hold.status()).isEqualTo(HoldStatus.AUTHORIZED);
        assertThat(hold.amount()).isEqualTo(sar(100));
        assertThat(hold.capturedAmount()).isEqualTo(sar(0));
        assertThat(hold.expiresAt()).isEqualTo(EXPIRES_AT);
        assertThat(hold.createdAt()).isEqualTo(NOW);
        assertThat(hold.updatedAt()).isEqualTo(NOW);
    }

    @Test
    void authorizeWithZeroAmountIsRejected() {
        assertThatThrownBy(() -> authorized(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void authorizeWithZeroOrNegativeTtlIsRejected() {
        assertThatThrownBy(() -> Hold.authorize(UUID.randomUUID(), UUID.randomUUID(), sar(100), NOW, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Hold.authorize(UUID.randomUUID(), UUID.randomUUID(), sar(100), NOW,
                Duration.ofSeconds(-1))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void holdWithAMissingFieldIsRejected() {
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> hold(null, sar(100), sar(0), HoldStatus.AUTHORIZED, EXPIRES_AT))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Hold(id, id, sar(100), sar(0), null, EXPIRES_AT, NOW, NOW))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Hold(id, id, null, sar(0), HoldStatus.AUTHORIZED, EXPIRES_AT, NOW, NOW))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Hold(id, id, sar(100), null, HoldStatus.AUTHORIZED, EXPIRES_AT, NOW, NOW))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Hold(id, id, sar(100), sar(0), HoldStatus.AUTHORIZED, null, NOW, NOW))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Hold(id, id, sar(100), sar(0), HoldStatus.AUTHORIZED, EXPIRES_AT, null, NOW))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Hold(id, id, sar(100), sar(0), HoldStatus.AUTHORIZED, EXPIRES_AT, NOW, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void holdWithAZeroOrNegativeAmountIsRejected() {
        assertThatThrownBy(() -> hold(UUID.randomUUID(), sar(0), sar(0), HoldStatus.AUTHORIZED, EXPIRES_AT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hold(UUID.randomUUID(), sar(-1), sar(0), HoldStatus.AUTHORIZED, EXPIRES_AT))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void holdWithAnInconsistentCapturedAmountIsRejected() {
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> hold(id, sar(100), sar(-1), HoldStatus.AUTHORIZED, EXPIRES_AT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hold(id, sar(100), sar(101), HoldStatus.CAPTURED, EXPIRES_AT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hold(id, sar(100), new Money(0, Currency.getInstance("USD")),
                HoldStatus.AUTHORIZED, EXPIRES_AT)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hold(id, sar(100), sar(0), HoldStatus.CAPTURED, EXPIRES_AT))
                .isInstanceOf(IllegalArgumentException.class);
        for (HoldStatus status : new HoldStatus[] {HoldStatus.AUTHORIZED, HoldStatus.RELEASED, HoldStatus.EXPIRED}) {
            assertThatThrownBy(() -> hold(id, sar(100), sar(1), status, EXPIRES_AT))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void holdThatExpiresBeforeItIsCreatedIsRejected() {
        assertThatThrownBy(() -> hold(UUID.randomUUID(), sar(100), sar(0), HoldStatus.AUTHORIZED, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void captureAboveTheHoldOnAFinishedOrExpiredHoldIsAConflict() {
        Hold released = authorized(100).release(NOW);

        assertThatThrownBy(() -> released.capture(sar(101), NOW)).isInstanceOf(HoldStateConflictException.class);
        assertThatThrownBy(() -> authorized(100).capture(sar(101), EXPIRES_AT))
                .isInstanceOf(HoldStateConflictException.class);
        assertThatThrownBy(() -> authorized(100).capture(sar(0), EXPIRES_AT))
                .isInstanceOf(HoldStateConflictException.class);
    }

    @Test
    void captureAtExpiryIsAConflict() {
        assertThatThrownBy(() -> authorized(100).capture(sar(100), EXPIRES_AT))
                .isInstanceOf(HoldStateConflictException.class);
    }

    @Test
    void captureOneMillisecondBeforeExpiryWorks() {
        Instant almostExpired = EXPIRES_AT.minusMillis(1);

        Hold captured = authorized(100).capture(sar(100), almostExpired);

        assertThat(captured.status()).isEqualTo(HoldStatus.CAPTURED);
        assertThat(captured.capturedAmount()).isEqualTo(sar(100));
        assertThat(captured.updatedAt()).isEqualTo(almostExpired);
    }

    @Test
    void fullCaptureLeavesNoRemainder() {
        assertThat(authorized(100).capture(sar(100), NOW).remainderAfterCapture()).isEqualTo(sar(0));
    }

    @Test
    void partialCaptureLeavesTheRest() {
        assertThat(authorized(100).capture(sar(1), NOW).remainderAfterCapture()).isEqualTo(sar(99));
    }

    @Test
    void captureAboveTheHoldIsRejected() {
        Hold hold = authorized(100);

        assertThatThrownBy(() -> hold.capture(sar(101), NOW))
                .isInstanceOfSatisfying(CaptureExceedsHoldException.class,
                        e -> assertThat(e.holdId()).isEqualTo(hold.id()));
    }

    @Test
    void captureOfZeroIsRejected() {
        assertThatThrownBy(() -> authorized(100).capture(sar(0), NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void releaseAfterExpiryWorks() {
        Hold released = authorized(100).release(EXPIRES_AT.plusSeconds(1));

        assertThat(released.status()).isEqualTo(HoldStatus.RELEASED);
    }

    @Test
    void expireOneMillisecondBeforeExpiryIsAConflict() {
        assertThatThrownBy(() -> authorized(100).expire(EXPIRES_AT.minusMillis(1)))
                .isInstanceOf(HoldStateConflictException.class);
    }

    @Test
    void expireAtExpiryWorks() {
        assertThat(authorized(100).expire(EXPIRES_AT).status()).isEqualTo(HoldStatus.EXPIRED);
    }

    @ParameterizedTest
    @EnumSource(value = HoldStatus.class, names = {"CAPTURED", "RELEASED", "EXPIRED"})
    void finishedHoldAcceptsNoTransition(HoldStatus status) {
        Hold finished = new Hold(UUID.randomUUID(), UUID.randomUUID(), sar(100),
                sar(status == HoldStatus.CAPTURED ? 100 : 0), status, EXPIRES_AT, NOW, NOW);
        Instant afterExpiry = EXPIRES_AT.plusSeconds(1);

        assertConflict(finished, status, (hold, now) -> hold.capture(sar(10), now), NOW);
        assertConflict(finished, status, (hold, now) -> hold.release(now), afterExpiry);
        assertConflict(finished, status, (hold, now) -> hold.expire(now), afterExpiry);
    }

    private static void assertConflict(Hold hold, HoldStatus status, BiFunction<Hold, Instant, Hold> transition,
            Instant now) {
        assertThatThrownBy(() -> transition.apply(hold, now))
                .isInstanceOfSatisfying(HoldStateConflictException.class, e -> {
                    assertThat(e.holdId()).isEqualTo(hold.id());
                    assertThat(e.status()).isEqualTo(status);
                });
    }

    private static Hold hold(UUID id, Money amount, Money captured, HoldStatus status, Instant expiresAt) {
        return new Hold(id, UUID.randomUUID(), amount, captured, status, expiresAt, NOW, NOW);
    }

    private static Hold authorized(long minorUnits) {
        return Hold.authorize(UUID.randomUUID(), UUID.randomUUID(), sar(minorUnits), NOW, TTL);
    }

    private static Money sar(long minorUnits) {
        return new Money(minorUnits, SAR);
    }
}
