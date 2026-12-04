package com.walletcore.payout.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Currency;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.walletcore.ledger.domain.Money;

class PayoutTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final Instant NOW = Instant.parse("2026-12-04T10:00:00Z");
    private static final Instant LATER = NOW.plusSeconds(30);
    private static final Instant NEXT = NOW.plusSeconds(120);

    static Stream<Arguments> everyPairOfStatuses() {
        return Stream.of(PayoutStatus.values())
                .flatMap(from -> Stream.of(PayoutStatus.values()).map(to -> Arguments.of(from, to)));
    }

    private static boolean isInTheDocumentedTable(PayoutStatus from, PayoutStatus to) {
        return from == PayoutStatus.REQUESTED && (to == PayoutStatus.PROCESSING || to == PayoutStatus.SETTLED)
                || from == PayoutStatus.PROCESSING && (to == PayoutStatus.SETTLED || to == PayoutStatus.FAILED
                        || to == PayoutStatus.REQUESTED)
                || from == PayoutStatus.SETTLED && to == PayoutStatus.REVERSED;
    }

    @ParameterizedTest
    @MethodSource("everyPairOfStatuses")
    void aTransitionIsAllowedExactlyWhenTheTableSaysSo(PayoutStatus from, PayoutStatus to) {
        Payout payout = payoutIn(from);

        if (isInTheDocumentedTable(from, to)) {
            assertThat(moveTo(payout, to).status()).isEqualTo(to);
        } else {
            assertThatThrownBy(() -> moveTo(payout, to))
                    .isInstanceOfSatisfying(PayoutStateConflictException.class, e -> {
                        assertThat(e.payoutId()).isEqualTo(payout.id());
                        assertThat(e.status()).isEqualTo(from);
                    });
        }
    }

    @Test
    void requestStartsRequestedWithNoAttemptsAndDueNow() {
        UUID id = UUID.randomUUID();
        UUID walletId = UUID.randomUUID();

        Payout payout = Payout.request(id, walletId, sar(100), "IBAN-1", NOW);

        assertThat(payout).isEqualTo(new Payout(id, walletId, sar(100), "IBAN-1", PayoutStatus.REQUESTED,
                0, NOW, null, NOW, NOW));
    }

    @Test
    void claimAddsOneAttemptAndSetsTheNextCheck() {
        Payout retried = payout(UUID.randomUUID(), sar(100), "IBAN-1", PayoutStatus.REQUESTED, 2, NOW, null);

        Payout claimed = retried.claim(LATER, NEXT);

        assertThat(claimed).isEqualTo(new Payout(retried.id(), retried.walletId(), sar(100), "IBAN-1",
                PayoutStatus.PROCESSING, 3, NEXT, null, NOW, LATER));
    }

    @Test
    void everyOtherTransitionKeepsTheAttemptsAndTheIdentityFields() {
        Payout processing = payout(UUID.randomUUID(), sar(100), "IBAN-1", PayoutStatus.PROCESSING, 3, NOW, null);
        Payout settled = payout(UUID.randomUUID(), sar(100), "IBAN-1", PayoutStatus.SETTLED, 3, null, null);

        assertThat(processing.settle(LATER)).isEqualTo(new Payout(processing.id(), processing.walletId(), sar(100),
                "IBAN-1", PayoutStatus.SETTLED, 3, null, null, NOW, LATER));
        assertThat(processing.fail(PayoutFailureReason.REJECTED_BY_BANK, LATER)).isEqualTo(new Payout(
                processing.id(), processing.walletId(), sar(100), "IBAN-1", PayoutStatus.FAILED, 3, null,
                PayoutFailureReason.REJECTED_BY_BANK, NOW, LATER));
        assertThat(processing.retryAt(NEXT, LATER)).isEqualTo(new Payout(processing.id(), processing.walletId(),
                sar(100), "IBAN-1", PayoutStatus.REQUESTED, 3, NEXT, null, NOW, LATER));
        assertThat(settled.reverse(LATER)).isEqualTo(new Payout(settled.id(), settled.walletId(), sar(100),
                "IBAN-1", PayoutStatus.REVERSED, 3, null, null, NOW, LATER));
    }

    @Test
    void checkAgainKeepsStatusAttemptsAndUpdatedAt() {
        Payout processing = payoutIn(PayoutStatus.REQUESTED).claim(LATER, NEXT);

        Payout checked = processing.checkAgainAt(NEXT.plusSeconds(120));

        assertThat(checked).isEqualTo(new Payout(processing.id(), processing.walletId(), processing.amount(),
                processing.destination(), PayoutStatus.PROCESSING, 1, NEXT.plusSeconds(120), null, NOW, LATER));
    }

    @Test
    void failKeepsTheReasonAndClearsTheNextAction() {
        Payout failed = payoutIn(PayoutStatus.PROCESSING).fail(PayoutFailureReason.ATTEMPTS_EXHAUSTED, LATER);

        assertThat(failed.status()).isEqualTo(PayoutStatus.FAILED);
        assertThat(failed.failureReason()).isEqualTo(PayoutFailureReason.ATTEMPTS_EXHAUSTED);
        assertThat(failed.nextActionAt()).isNull();
        assertThat(failed.updatedAt()).isEqualTo(LATER);
    }

    @Test
    void retryGoesBackToRequestedDueAtTheGivenTimeAndKeepsTheAttempts() {
        Payout retried = payoutIn(PayoutStatus.PROCESSING).retryAt(NEXT, LATER);

        assertThat(retried.status()).isEqualTo(PayoutStatus.REQUESTED);
        assertThat(retried.attempts()).isEqualTo(1);
        assertThat(retried.nextActionAt()).isEqualTo(NEXT);
        assertThat(retried.updatedAt()).isEqualTo(LATER);
    }

    @Test
    void settleAndReverseClearTheNextAction() {
        Payout settled = payoutIn(PayoutStatus.PROCESSING).settle(LATER);
        Payout reversed = settled.reverse(NEXT);

        assertThat(settled.nextActionAt()).isNull();
        assertThat(reversed.status()).isEqualTo(PayoutStatus.REVERSED);
        assertThat(reversed.nextActionAt()).isNull();
        assertThat(reversed.updatedAt()).isEqualTo(NEXT);
    }

    @ParameterizedTest
    @MethodSource("statusesOtherThanProcessing")
    void checkAgainOutsideProcessingIsAConflict(PayoutStatus status) {
        Payout payout = payoutIn(status);

        assertThatThrownBy(() -> payout.checkAgainAt(NEXT))
                .isInstanceOfSatisfying(PayoutStateConflictException.class,
                        e -> assertThat(e.status()).isEqualTo(status));
    }

    static Stream<PayoutStatus> statusesOtherThanProcessing() {
        return Stream.of(PayoutStatus.values()).filter(status -> status != PayoutStatus.PROCESSING);
    }

    @Test
    void aRecordWithAMissingFieldIsRejected() {
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> payout(null, sar(100), "IBAN-1", PayoutStatus.REQUESTED, 0, NOW, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> payout(id, null, "IBAN-1", PayoutStatus.REQUESTED, 0, NOW, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Payout(id, null, sar(100), "IBAN-1", PayoutStatus.REQUESTED, 0, NOW, null, NOW, NOW))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> payout(id, sar(100), null, PayoutStatus.REQUESTED, 0, NOW, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> payout(id, sar(100), "IBAN-1", null, 0, NOW, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Payout(id, id, sar(100), "IBAN-1", PayoutStatus.REQUESTED, 0, NOW, null, null,
                NOW)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Payout(id, id, sar(100), "IBAN-1", PayoutStatus.REQUESTED, 0, NOW, null, NOW,
                null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void aRecordWithAnAmountNotAboveZeroIsRejected() {
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> payout(id, sar(0), "IBAN-1", PayoutStatus.REQUESTED, 0, NOW, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> payout(id, sar(-1), "IBAN-1", PayoutStatus.REQUESTED, 0, NOW, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aRecordWithNegativeAttemptsIsRejected() {
        assertThatThrownBy(() -> payout(UUID.randomUUID(), sar(100), "IBAN-1", PayoutStatus.REQUESTED, -1, NOW, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aRecordWithABlankDestinationIsRejected() {
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> payout(id, sar(100), "", PayoutStatus.REQUESTED, 0, NOW, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> payout(id, sar(100), "   ", PayoutStatus.REQUESTED, 0, NOW, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u2003", "a\u0000b", "a\u0007b", "caf\u00e9", "\u65e5\u672c", "line\nbreak", "tab\tbed"})
    void aDestinationWithBlankNonAsciiOrControlCharactersIsRejected(String destination) {
        assertThatThrownBy(() -> payout(UUID.randomUUID(), sar(100), destination, PayoutStatus.REQUESTED, 0, NOW, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aDestinationWithSpacesInsideAndEveryPrintableAsciiCharacterIsAccepted() {
        String printable = "a b" + "!~";

        assertThat(payout(UUID.randomUUID(), sar(100), printable, PayoutStatus.REQUESTED, 0, NOW, null).destination())
                .isEqualTo(printable);
    }

    @Test
    void aDestinationIsAcceptedUpToSixtyFourCharactersAndRejectedBeyond() {
        UUID id = UUID.randomUUID();

        assertThat(payout(id, sar(100), "x".repeat(64), PayoutStatus.REQUESTED, 0, NOW, null).destination())
                .hasSize(64);
        assertThatThrownBy(() -> payout(id, sar(100), "x".repeat(65), PayoutStatus.REQUESTED, 0, NOW, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aFailureReasonIsRequiredExactlyWhenTheStatusIsFailed() {
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> payout(id, sar(100), "IBAN-1", PayoutStatus.FAILED, 1, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        for (PayoutStatus status : statusesOtherThanFailed()) {
            Instant nextAction = status == PayoutStatus.REQUESTED || status == PayoutStatus.PROCESSING ? NOW : null;
            assertThatThrownBy(() -> payout(id, sar(100), "IBAN-1", status, 1, nextAction,
                    PayoutFailureReason.REJECTED_BY_BANK)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void aNextActionIsRequiredExactlyWhenTheStatusIsRequestedOrProcessing() {
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> payout(id, sar(100), "IBAN-1", PayoutStatus.REQUESTED, 0, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> payout(id, sar(100), "IBAN-1", PayoutStatus.PROCESSING, 1, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> payout(id, sar(100), "IBAN-1", PayoutStatus.SETTLED, 1, NOW, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> payout(id, sar(100), "IBAN-1", PayoutStatus.REVERSED, 1, NOW, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> payout(id, sar(100), "IBAN-1", PayoutStatus.FAILED, 1, NOW,
                PayoutFailureReason.REJECTED_BY_BANK)).isInstanceOf(IllegalArgumentException.class);
    }

    private static PayoutStatus[] statusesOtherThanFailed() {
        return Stream.of(PayoutStatus.values()).filter(status -> status != PayoutStatus.FAILED)
                .toArray(PayoutStatus[]::new);
    }

    private static Payout moveTo(Payout payout, PayoutStatus target) {
        return switch (target) {
            case PROCESSING -> payout.claim(LATER, NEXT);
            case SETTLED -> payout.settle(LATER);
            case FAILED -> payout.fail(PayoutFailureReason.REJECTED_BY_BANK, LATER);
            case REQUESTED -> payout.retryAt(NEXT, LATER);
            case REVERSED -> payout.reverse(LATER);
        };
    }

    private static Payout payoutIn(PayoutStatus status) {
        boolean waiting = status == PayoutStatus.REQUESTED || status == PayoutStatus.PROCESSING;
        return payout(UUID.randomUUID(), sar(100), "IBAN-1", status, status == PayoutStatus.REQUESTED ? 0 : 1,
                waiting ? NOW : null, status == PayoutStatus.FAILED ? PayoutFailureReason.REJECTED_BY_BANK : null);
    }

    private static Payout payout(UUID id, Money amount, String destination, PayoutStatus status, int attempts,
            Instant nextActionAt, PayoutFailureReason reason) {
        return new Payout(id, UUID.randomUUID(), amount, destination, status, attempts,
                nextActionAt, reason, NOW, NOW);
    }

    private static Money sar(long minorUnits) {
        return new Money(minorUnits, SAR);
    }
}
