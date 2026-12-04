package com.walletcore.payout.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import com.walletcore.ledger.domain.Money;
import com.walletcore.payout.domain.BankPaymentStatus;
import com.walletcore.payout.domain.BankSubmitOutcome;
import com.walletcore.payout.domain.BankTimeoutException;

class MockBankTest {

    private static final Money AMOUNT = new Money(300, Currency.getInstance("SAR"));
    private static final String DESTINATION = "IBAN-1";
    private static final long TIMEOUT_SECONDS = 60;
    private static final int PARALLEL_SUBMITS = 8;
    private static final int PARALLEL_REFERENCES = 2000;
    private static final int COMPARED_REFERENCES = 200;

    @Test
    void withAllRatesAtZeroEverySubmitIsAcceptedAndStatusIsSettled() {
        MockBank bank = bank(0, 0, 0, 0);
        UUID reference = UUID.randomUUID();

        assertThat(bank.submit(reference, AMOUNT, DESTINATION)).isEqualTo(BankSubmitOutcome.ACCEPTED);
        assertThat(bank.status(reference)).isEqualTo(BankPaymentStatus.SETTLED);
    }

    @Test
    void aRejectedReferenceStaysRejected() {
        MockBank bank = bank(3, 0, 0, 0, 0.5);
        List<UUID> references = references(COMPARED_REFERENCES);

        List<BankSubmitOutcome> firstAnswers = references.stream()
                .map(reference -> bank.submit(reference, AMOUNT, DESTINATION)).toList();

        assertThat(Set.copyOf(firstAnswers)).containsExactlyInAnyOrder(
                BankSubmitOutcome.ACCEPTED, BankSubmitOutcome.REJECTED);
        for (int i = 0; i < references.size(); i++) {
            UUID reference = references.get(i);
            BankSubmitOutcome first = firstAnswers.get(i);
            assertThat(bank.submit(reference, AMOUNT, DESTINATION)).isEqualTo(first);
            assertThat(bank.status(reference)).isEqualTo(first == BankSubmitOutcome.ACCEPTED
                    ? BankPaymentStatus.SETTLED : BankPaymentStatus.REJECTED);
        }
    }

    @Test
    void aTemporaryFailureIsNotRemembered() {
        MockBank bank = bank(0, 0, 1, 0);
        UUID reference = UUID.randomUUID();

        assertThat(bank.submit(reference, AMOUNT, DESTINATION)).isEqualTo(BankSubmitOutcome.NOT_PROCESSED);
        assertThat(bank.status(reference)).isEqualTo(BankPaymentStatus.NOT_FOUND);
    }

    @Test
    void aTemporaryFailureIsDecidedBeforeATimeout() {
        MockBank bank = bank(1, 1, 1, 0);

        assertThat(bank.submit(UUID.randomUUID(), AMOUNT, DESTINATION)).isEqualTo(BankSubmitOutcome.NOT_PROCESSED);
    }

    @Test
    void aTimeoutThatWasProcessedIsVisibleInStatus() {
        MockBank bank = bank(1, 1, 0, 0);
        UUID reference = UUID.randomUUID();

        assertThatThrownBy(() -> bank.submit(reference, AMOUNT, DESTINATION))
                .isInstanceOf(BankTimeoutException.class);

        assertThat(bank.status(reference)).isEqualTo(BankPaymentStatus.SETTLED);
        assertThat(bank.submit(reference, AMOUNT, DESTINATION)).isEqualTo(BankSubmitOutcome.ACCEPTED);
    }

    @Test
    void aTimeoutThatWasNotProcessedLeavesNothing() {
        MockBank bank = bank(1, 0, 0, 0);
        UUID reference = UUID.randomUUID();

        assertThatThrownBy(() -> bank.submit(reference, AMOUNT, DESTINATION))
                .isInstanceOf(BankTimeoutException.class);

        assertThat(bank.status(reference)).isEqualTo(BankPaymentStatus.NOT_FOUND);
    }

    @Test
    void theSameSeedGivesTheSameAnswers() {
        MockBank first = bank(7, 0.2, 0.5, 0.2, 0.3);
        MockBank second = bank(7, 0.2, 0.5, 0.2, 0.3);
        List<UUID> references = references(COMPARED_REFERENCES);

        List<String> firstAnswers = references.stream().map(reference -> answer(first, reference)).toList();
        List<String> secondAnswers = references.stream().map(reference -> answer(second, reference)).toList();

        assertThat(firstAnswers).isEqualTo(secondAnswers);
        assertThat(Set.copyOf(firstAnswers)).hasSizeGreaterThan(2);
    }

    @Test
    void parallelSubmitsOfOneReferenceGetOneOutcome() throws Exception {
        MockBank bank = bank(0, 0, 0, 0.5);
        List<UUID> references = references(PARALLEL_REFERENCES);
        CyclicBarrier barrier = new CyclicBarrier(PARALLEL_SUBMITS);
        ExecutorService pool = Executors.newFixedThreadPool(PARALLEL_SUBMITS);
        try {
            List<Future<List<BankSubmitOutcome>>> perThread = new ArrayList<>();
            for (int i = 0; i < PARALLEL_SUBMITS; i++) {
                perThread.add(pool.submit(() -> {
                    List<BankSubmitOutcome> answers = new ArrayList<>();
                    for (UUID reference : references) {
                        barrier.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                        answers.add(bank.submit(reference, AMOUNT, DESTINATION));
                    }
                    return answers;
                }));
            }
            List<List<BankSubmitOutcome>> answers = new ArrayList<>();
            for (Future<List<BankSubmitOutcome>> future : perThread) {
                answers.add(future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            }

            for (int i = 0; i < references.size(); i++) {
                int reference = i;
                assertThat(answers.stream().map(threadAnswers -> threadAnswers.get(reference)).collect(Collectors.toSet()))
                        .as("answers for reference %d", reference).hasSize(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static List<UUID> references(int count) {
        List<UUID> references = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            references.add(UUID.randomUUID());
        }
        return references;
    }

    private static String answer(MockBank bank, UUID reference) {
        try {
            return bank.submit(reference, AMOUNT, DESTINATION) + "/" + bank.status(reference);
        } catch (BankTimeoutException timeout) {
            return "TIMEOUT/" + bank.status(reference);
        }
    }

    @Test
    void aRateOutsideZeroToOneIsRejectedWithTheSettingName() {
        assertThatThrownBy(() -> bank(1.5, 0, 0, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("payouts.mock-bank.timeout-rate");
        assertThatThrownBy(() -> bank(0, -0.1, 0, 0)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payouts.mock-bank.processed-before-timeout-rate");
        assertThatThrownBy(() -> bank(0, 0, 1.5, 0)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payouts.mock-bank.temporary-failure-rate");
        assertThatThrownBy(() -> bank(0, 0, 0, -0.1)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payouts.mock-bank.rejection-rate");
    }

    private static MockBank bank(double timeoutRate, double processedBeforeTimeoutRate,
            double temporaryFailureRate, double rejectionRate) {
        return bank(1, timeoutRate, processedBeforeTimeoutRate, temporaryFailureRate, rejectionRate);
    }

    private static MockBank bank(long seed, double timeoutRate, double processedBeforeTimeoutRate,
            double temporaryFailureRate, double rejectionRate) {
        return new MockBank(seed, timeoutRate, processedBeforeTimeoutRate, temporaryFailureRate, rejectionRate);
    }
}
