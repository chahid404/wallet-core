package com.walletcore.payout.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.walletcore.TestClock;
import com.walletcore.TestPostgres;
import com.walletcore.ledger.application.Ledger;
import com.walletcore.ledger.domain.InsufficientFundsException;
import com.walletcore.ledger.domain.Money;
import com.walletcore.ledger.infrastructure.LedgerRepository;
import com.walletcore.outbox.application.Outbox;
import com.walletcore.outbox.infrastructure.OutboxRepository;
import com.walletcore.payout.domain.BankPaymentStatus;
import com.walletcore.payout.domain.BankSubmitOutcome;
import com.walletcore.payout.domain.Payout;
import com.walletcore.payout.domain.PayoutFailureReason;
import com.walletcore.payout.domain.PayoutStateConflictException;
import com.walletcore.payout.domain.PayoutStatus;
import com.walletcore.payout.infrastructure.PayoutRepository;
import com.walletcore.payout.infrastructure.ScriptedBank;
import com.walletcore.wallet.application.WalletBalances;
import com.walletcore.wallet.application.Wallets;
import com.walletcore.wallet.domain.Wallet;
import com.walletcore.wallet.infrastructure.WalletRepository;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.RandomDistribution;
import net.jqwik.api.ShrinkingMode;
import net.jqwik.api.Tuple;
import net.jqwik.api.statistics.Statistics;

class PayoutInvariantsPropertyTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final String DESTINATION = "IBAN-1";
    private static final int WALLETS = 2;
    private static final int MAX_ATTEMPTS = 3;
    private static final long MAX_AMOUNT = 500;
    private static final long OPENING_TOP_UP = 1_000;
    private static final int MAX_ANSWERS_PER_RUN = 6;
    private static final int MAX_LOOP_CALLS = 10_000;
    private static final Duration RECONCILIATION_THRESHOLD = Duration.ofMinutes(2);
    private static final Duration BASE_DELAY = Duration.ofSeconds(2);
    private static final Duration MAX_DELAY = Duration.ofMinutes(5);
    private static final double JITTER_RATIO = 0.2;
    private static final Duration LONGER_THAN_ANY_DELAY = Duration.ofMinutes(6);
    private static final long SHORTEST_ADVANCE_MILLIS = Duration.ofSeconds(1).toMillis();
    private static final long LONGEST_ADVANCE_MILLIS = Duration.ofMinutes(10).toMillis();
    private static final String FINAL_STATUS_LABEL = "final status of every payout";

    private static final DataSource DATA_SOURCE = TestPostgres.dataSource();

    private final JdbcClient jdbc = JdbcClient.create(DATA_SOURCE);
    private final DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(DATA_SOURCE);
    private final TransactionTemplate tx = new TransactionTemplate(transactionManager);
    private final TestClock clock = new TestClock();
    private final ScriptedBank bank = new ScriptedBank();
    private final Outbox outbox = new Outbox(new OutboxRepository(jdbc), JsonMapper.builder().findAndAddModules()
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build());
    private final Ledger ledger = new Ledger(new LedgerRepository(jdbc), outbox);
    private final Wallets wallets = new Wallets(new WalletRepository(jdbc), ledger);
    private final PayoutRepository payoutRepository = new PayoutRepository(jdbc);
    private final PayoutTransitions transitions = new PayoutTransitions(outbox, new SimpleMeterRegistry());
    private final Payouts payouts = new Payouts(payoutRepository, wallets, ledger, transitions, clock);
    private final PayoutProcessor processor = new PayoutProcessor(payoutRepository, wallets, ledger, bank, clock,
            transactionManager, transitions, RECONCILIATION_THRESHOLD, MAX_ATTEMPTS, BASE_DELAY, MAX_DELAY,
            JITTER_RATIO);

    private enum SubmitAnswer {
        ACCEPTED, REJECTED, NOT_PROCESSED, TIMEOUT
    }

    private sealed interface Operation {
    }

    private record TopUp(int wallet, long amount) implements Operation {
    }

    private record RequestPayout(int wallet, long amount) implements Operation {
    }

    private record Drain(List<SubmitAnswer> answers) implements Operation {
    }

    private record Reconcile(List<BankPaymentStatus> answers) implements Operation {
    }

    private record Reverse(int payoutPick) implements Operation {
    }

    private record Advance(long millis) implements Operation {
    }

    private record Snapshot(List<Long> available, List<Payout> payouts, long entries) {
    }

    private static final class ModelPayout {

        private final UUID id;
        private final int wallet;
        private final long amount;
        private PayoutStatus status = PayoutStatus.REQUESTED;
        private int attempts;
        private PayoutFailureReason failureReason;
        private Instant earliestDue;
        private Instant latestDue;

        private ModelPayout(UUID id, int wallet, long amount, Instant requestedAt) {
            this.id = id;
            this.wallet = wallet;
            this.amount = amount;
            dueBetween(requestedAt, requestedAt);
        }

        private void dueBetween(Instant earliest, Instant latest) {
            this.earliestDue = earliest;
            this.latestDue = latest;
        }

        private boolean holdsFundsOutsideTheWallet() {
            return status == PayoutStatus.REQUESTED || status == PayoutStatus.PROCESSING
                    || status == PayoutStatus.SETTLED;
        }
    }

    private final List<Wallet> walletList = new ArrayList<>();
    private final List<ModelPayout> modelPayouts = new ArrayList<>();
    private final long[] topUps = new long[WALLETS];

    @Property(tries = 100, shrinking = ShrinkingMode.FULL)
    void randomPayoutOperationsKeepTheBooksBalanced(@ForAll("operations") List<Operation> operations) {
        walletList.clear();
        modelPayouts.clear();
        Arrays.fill(topUps, 0);
        for (int i = 0; i < WALLETS; i++) {
            Wallet wallet = tx.execute(s -> wallets.create("property", SAR)).wallet();
            tx.executeWithoutResult(s -> wallets.topUp(wallet.id(), sar(OPENING_TOP_UP)));
            walletList.add(wallet);
            topUps[i] = OPENING_TOP_UP;
        }
        try {
            for (Operation operation : operations) {
                Snapshot before = snapshot();
                if (applyAndReportRejection(operation)) {
                    assertThat(snapshot()).as("a rejected %s must change nothing", operation).isEqualTo(before);
                }
                assertInvariants(operation);
            }
            for (ModelPayout payout : modelPayouts) {
                Statistics.label(FINAL_STATUS_LABEL).collect(payout.status);
            }
            Statistics.label(FINAL_STATUS_LABEL).coverage(coverage -> {
                for (PayoutStatus status : PayoutStatus.values()) {
                    coverage.check(status).count(count -> count > 0);
                }
            });
        } finally {
            closeOpenPayouts();
        }
        assertThat(modelPayouts).allSatisfy(payout -> assertThat(payout.status)
                .isIn(PayoutStatus.SETTLED, PayoutStatus.FAILED, PayoutStatus.REVERSED));
        assertInvariants("closing the try");
    }

    private void closeOpenPayouts() {
        clock.advance(LONGER_THAN_ANY_DELAY);
        drain(List.of(SubmitAnswer.ACCEPTED));
        reconcile(List.of(BankPaymentStatus.SETTLED));
    }

    private boolean applyAndReportRejection(Operation operation) {
        return switch (operation) {
            case TopUp(var wallet, var amount) -> {
                tx.executeWithoutResult(s -> wallets.topUp(walletList.get(wallet).id(), sar(amount)));
                topUps[wallet] += amount;
                yield false;
            }
            case RequestPayout(var wallet, var amount) -> requestPayout(wallet, amount);
            case Drain(var answers) -> {
                drain(answers);
                yield false;
            }
            case Reconcile(var answers) -> {
                reconcile(answers);
                yield false;
            }
            case Reverse(var payoutPick) -> reverse(payoutPick);
            case Advance(var millis) -> {
                clock.advance(Duration.ofMillis(millis));
                yield false;
            }
        };
    }

    private boolean requestPayout(int wallet, long amount) {
        UUID walletId = walletList.get(wallet).id();
        if (amount > expectedAvailable(wallet)) {
            assertThatThrownBy(() -> tx.execute(s -> payouts.request(walletId, sar(amount), DESTINATION)))
                    .isInstanceOf(InsufficientFundsException.class);
            return true;
        }
        Payout requested = tx.execute(s -> payouts.request(walletId, sar(amount), DESTINATION));
        modelPayouts.add(new ModelPayout(requested.id(), wallet, amount, clock.instant()));
        return false;
    }

    private boolean reverse(int payoutPick) {
        if (modelPayouts.isEmpty()) {
            return false;
        }
        ModelPayout target = modelPayouts.get(payoutPick % modelPayouts.size());
        if (target.status != PayoutStatus.SETTLED) {
            assertThatThrownBy(() -> tx.execute(s -> payouts.reverse(target.id)))
                    .isInstanceOf(PayoutStateConflictException.class);
            return true;
        }
        tx.execute(s -> payouts.reverse(target.id));
        target.status = PayoutStatus.REVERSED;
        return false;
    }

    private void drain(List<SubmitAnswer> answers) {
        List<ModelPayout> due = modelPayouts.stream()
                .filter(payout -> payout.status == PayoutStatus.REQUESTED && isDue(payout)).toList();
        for (int i = 0; i < due.size(); i++) {
            scriptSubmit(due.get(i).id, answers.get(i % answers.size()));
        }
        runBounded(processor::processOneDuePayout, "calls to the worker");
        Instant now = clock.instant();
        for (int i = 0; i < due.size(); i++) {
            ModelPayout payout = due.get(i);
            payout.attempts++;
            switch (answers.get(i % answers.size())) {
                case ACCEPTED -> payout.status = PayoutStatus.SETTLED;
                case REJECTED -> fail(payout, PayoutFailureReason.REJECTED_BY_BANK);
                case NOT_PROCESSED -> retryOrFail(payout, now);
                case TIMEOUT -> startProcessing(payout, now);
            }
        }
    }

    private void reconcile(List<BankPaymentStatus> answers) {
        List<ModelPayout> due = modelPayouts.stream()
                .filter(payout -> payout.status == PayoutStatus.PROCESSING && isDue(payout)).toList();
        for (int i = 0; i < due.size(); i++) {
            bank.scriptStatus(due.get(i).id, answers.get(i % answers.size()));
        }
        runBounded(processor::reconcileOneStuckPayout, "calls to the reconciler");
        Instant now = clock.instant();
        for (int i = 0; i < due.size(); i++) {
            ModelPayout payout = due.get(i);
            switch (answers.get(i % answers.size())) {
                case SETTLED -> payout.status = PayoutStatus.SETTLED;
                case REJECTED -> fail(payout, PayoutFailureReason.REJECTED_BY_BANK);
                case NOT_FOUND -> retryOrFail(payout, now);
                case PENDING -> startProcessing(payout, now);
            }
        }
    }

    private static void runBounded(BooleanSupplier step, String what) {
        int calls = 0;
        while (step.getAsBoolean()) {
            assertThat(++calls).as(what).isLessThanOrEqualTo(MAX_LOOP_CALLS);
        }
    }

    private void scriptSubmit(UUID reference, SubmitAnswer answer) {
        switch (answer) {
            case ACCEPTED -> bank.scriptSubmits(reference, BankSubmitOutcome.ACCEPTED);
            case REJECTED -> bank.scriptSubmits(reference, BankSubmitOutcome.REJECTED);
            case NOT_PROCESSED -> bank.scriptSubmits(reference, BankSubmitOutcome.NOT_PROCESSED);
            case TIMEOUT -> bank.scriptSubmitTimeout(reference);
        }
    }

    private void fail(ModelPayout payout, PayoutFailureReason reason) {
        payout.status = PayoutStatus.FAILED;
        payout.failureReason = reason;
    }

    private void startProcessing(ModelPayout payout, Instant now) {
        payout.status = PayoutStatus.PROCESSING;
        payout.dueBetween(now.plus(RECONCILIATION_THRESHOLD), now.plus(RECONCILIATION_THRESHOLD));
    }

    private void retryOrFail(ModelPayout payout, Instant now) {
        if (payout.attempts >= MAX_ATTEMPTS) {
            fail(payout, PayoutFailureReason.ATTEMPTS_EXHAUSTED);
            return;
        }
        Duration delay = backoffAfter(payout.attempts);
        payout.status = PayoutStatus.REQUESTED;
        payout.dueBetween(now.plus(delay), now.plus(delay).plusMillis((long) (delay.toMillis() * JITTER_RATIO)));
    }

    private static Duration backoffAfter(int attempts) {
        Duration exponential = BASE_DELAY.multipliedBy(1L << (attempts - 1));
        return exponential.compareTo(MAX_DELAY) > 0 ? MAX_DELAY : exponential;
    }

    private boolean isDue(ModelPayout payout) {
        Instant now = clock.instant();
        if (!now.isBefore(payout.latestDue)) {
            return true;
        }
        if (now.isBefore(payout.earliestDue)) {
            return false;
        }
        Instant scheduled = jdbc.sql("select next_action_at from payout where id = ?").param(payout.id)
                .query(OffsetDateTime.class).single().toInstant();
        assertThat(scheduled).as("the jittered backoff of payout %s", payout.id)
                .isBetween(payout.earliestDue, payout.latestDue);
        payout.dueBetween(scheduled, scheduled);
        return !scheduled.isAfter(now);
    }

    private long expectedAvailable(int wallet) {
        return topUps[wallet] - fundsOutsideTheWallet(wallet);
    }

    private long fundsOutsideTheWallet(int wallet) {
        return modelPayouts.stream()
                .filter(payout -> payout.wallet == wallet && payout.holdsFundsOutsideTheWallet())
                .mapToLong(payout -> payout.amount).sum();
    }

    private void assertInvariants(Object after) {
        for (ModelPayout expected : modelPayouts) {
            Payout stored = payoutRepository.find(expected.id).orElseThrow();
            assertThat(stored.status()).as("status of payout %s after %s", expected.id, after)
                    .isEqualTo(expected.status);
            assertThat(stored.attempts()).as("attempts of payout %s after %s", expected.id, after)
                    .isEqualTo(expected.attempts).isLessThanOrEqualTo(MAX_ATTEMPTS);
            assertThat(stored.failureReason()).as("failure reason of payout %s after %s", expected.id, after)
                    .isEqualTo(expected.failureReason);
        }
        for (int i = 0; i < WALLETS; i++) {
            Wallet wallet = walletList.get(i);
            WalletBalances balances = tx.execute(s -> wallets.get(wallet.id()));
            assertThat(balances.available().minorUnits() + fundsOutsideTheWallet(i))
                    .as("available plus open and settled payouts of wallet %d after %s", i, after)
                    .isEqualTo(topUps[i]);
            long storedBalance = jdbc.sql("select balance from account_balance where account_id = ?")
                    .param(wallet.availableAccountId()).query(Long.class).single();
            long sumOfEntries = jdbc.sql("select coalesce(sum(amount), 0) from ledger_entry where account_id = ?")
                    .param(wallet.availableAccountId()).query(Long.class).single();
            assertThat(storedBalance).as("stored balance of wallet %d after %s", i, after).isEqualTo(sumOfEntries);
        }
        BigDecimal globalSum = jdbc.sql("select coalesce(sum(amount), 0) from ledger_entry")
                .query(BigDecimal.class).single();
        assertThat(globalSum).as("sum of all ledger entries after %s", after).isEqualByComparingTo(BigDecimal.ZERO);
    }

    private Snapshot snapshot() {
        List<Long> available = new ArrayList<>();
        List<UUID> accountIds = new ArrayList<>();
        for (Wallet wallet : walletList) {
            available.add(tx.execute(s -> wallets.get(wallet.id())).available().minorUnits());
            accountIds.add(wallet.availableAccountId());
        }
        List<Payout> stored = new ArrayList<>();
        for (ModelPayout payout : modelPayouts) {
            stored.add(payoutRepository.find(payout.id).orElseThrow());
        }
        long entries = jdbc.sql("select count(*) from ledger_entry where account_id = any(?)")
                .param(accountIds.toArray(UUID[]::new)).query(Long.class).single();
        return new Snapshot(available, stored, entries);
    }

    @Provide
    Arbitrary<List<Operation>> operations() {
        Arbitrary<Integer> wallet = Arbitraries.integers().between(0, WALLETS - 1);
        Arbitrary<Long> amount = Arbitraries.longs().between(1, MAX_AMOUNT)
                .withDistribution(RandomDistribution.uniform());
        Arbitrary<Integer> pick = Arbitraries.integers().between(0, 1_000)
                .withDistribution(RandomDistribution.uniform());
        Arbitrary<Operation> topUp = Combinators.combine(wallet, amount).as(TopUp::new);
        Arbitrary<Operation> request = Combinators.combine(wallet, amount).as(RequestPayout::new);
        Arbitrary<Operation> drain = Arbitraries.of(SubmitAnswer.class).list()
                .ofMinSize(1).ofMaxSize(MAX_ANSWERS_PER_RUN).withSizeDistribution(RandomDistribution.uniform())
                .map(Drain::new);
        Arbitrary<Operation> reconcile = Arbitraries.of(BankPaymentStatus.class).list()
                .ofMinSize(1).ofMaxSize(MAX_ANSWERS_PER_RUN).withSizeDistribution(RandomDistribution.uniform())
                .map(Reconcile::new);
        Arbitrary<Operation> reverse = pick.map(Reverse::new);
        Arbitrary<Operation> advance = Arbitraries.longs()
                .between(SHORTEST_ADVANCE_MILLIS, LONGEST_ADVANCE_MILLIS)
                .withDistribution(RandomDistribution.uniform()).map(Advance::new);
        return Arbitraries.frequencyOf(
                Tuple.of(3, topUp),
                Tuple.of(5, request),
                Tuple.of(5, drain),
                Tuple.of(4, reconcile),
                Tuple.of(3, reverse),
                Tuple.of(5, advance))
                .list().ofMinSize(1).ofMaxSize(40).withSizeDistribution(RandomDistribution.uniform());
    }

    private static Money sar(long minorUnits) {
        return new Money(minorUnits, SAR);
    }
}
