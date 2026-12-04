package com.walletcore.payout.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Currency;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.annotation.Transactional;

import com.walletcore.TestClock;
import com.walletcore.TestPostgres;
import com.walletcore.ledger.domain.Money;
import com.walletcore.payout.domain.Payout;
import com.walletcore.payout.domain.PayoutFailureReason;
import com.walletcore.payout.domain.PayoutStatus;
import com.walletcore.wallet.application.Wallets;

@SpringBootTest
@Import(TestPostgres.Config.class)
@Transactional
class PayoutRepositoryTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final Instant LONG_BEFORE_THE_TEST_CLOCK = Instant.parse("2000-01-01T00:00:00Z");

    @Autowired
    PayoutRepository payouts;

    @Autowired
    Wallets wallets;

    @Autowired
    TestClock clock;

    @Test
    void aPayoutSurvivesAnInsertAndAFindUnchanged() {
        Payout payout = requested();

        payouts.insert(payout);

        assertThat(payouts.find(payout.id())).contains(payout);
        assertThat(payouts.findForUpdate(payout.id())).contains(payout);
    }

    @Test
    void updateStoresStatusAttemptsNextActionReasonAndUpdatedAt() {
        Payout payout = requested();
        payouts.insert(payout);
        Instant later = payout.createdAt().plusSeconds(5);
        Payout failed = payout.claim(later, later.plusSeconds(120)).fail(PayoutFailureReason.REJECTED_BY_BANK, later);

        payouts.update(failed);

        assertThat(payouts.find(payout.id())).contains(failed);
    }

    @Test
    void aFencedUpdateOnlyWritesWhileTheSameAttemptIsStillProcessing() {
        Payout payout = requested();
        payouts.insert(payout);
        Instant later = payout.createdAt().plusSeconds(5);
        Payout processing = payout.claim(later, later.plusSeconds(120));
        payouts.update(processing);

        assertThat(payouts.updateIfStillClaimed(processing.settle(later), 2)).isFalse();
        assertThat(payouts.find(payout.id())).contains(processing);
        assertThat(payouts.updateIfStillClaimed(processing.settle(later), 1)).isTrue();
        assertThat(payouts.find(payout.id()).orElseThrow().status()).isEqualTo(PayoutStatus.SETTLED);
        assertThat(payouts.updateIfStillClaimed(processing.settle(later), 1)).isFalse();
    }

    @Test
    void theDueQueryFindsOnlyThePayoutsOfTheAskedStatusThatAreDue() {
        Payout payout = requestedAt(LONG_BEFORE_THE_TEST_CLOCK);
        payouts.insert(payout);
        Instant due = payout.nextActionAt();

        assertThat(payouts.findOneDueForUpdateSkippingLocked(PayoutStatus.REQUESTED, due.minusSeconds(1))).isEmpty();
        assertThat(payouts.findOneDueForUpdateSkippingLocked(PayoutStatus.PROCESSING, due.plusSeconds(1))).isEmpty();
        assertThat(payouts.findOneDueForUpdateSkippingLocked(PayoutStatus.REQUESTED, due)).contains(payout);
    }

    @Test
    void theDueQueryTakesTheOldestDuePayoutFirst() {
        Payout older = requestedAt(LONG_BEFORE_THE_TEST_CLOCK);
        Payout newer = requestedAt(LONG_BEFORE_THE_TEST_CLOCK.plusSeconds(1));
        payouts.insert(newer);
        payouts.insert(older);
        Instant bothDue = newer.nextActionAt();

        assertThat(payouts.findOneDueForUpdateSkippingLocked(PayoutStatus.REQUESTED, bothDue)).contains(older);
    }

    private Payout requested() {
        return requestedAt(clock.instant());
    }

    private Payout requestedAt(Instant now) {
        UUID walletId = wallets.create("owner", SAR).wallet().id();
        return Payout.request(UUID.randomUUID(), walletId, new Money(100, SAR), "IBAN-1", now);
    }
}
