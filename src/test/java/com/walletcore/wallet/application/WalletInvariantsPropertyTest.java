package com.walletcore.wallet.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Currency;
import java.util.List;
import java.util.UUID;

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
import com.walletcore.wallet.domain.CaptureExceedsHoldException;
import com.walletcore.wallet.domain.Hold;
import com.walletcore.wallet.domain.HoldStateConflictException;
import com.walletcore.wallet.domain.HoldStatus;
import com.walletcore.wallet.domain.Wallet;
import com.walletcore.wallet.infrastructure.HoldRepository;
import com.walletcore.wallet.infrastructure.WalletRepository;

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

class WalletInvariantsPropertyTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final Duration TTL = Duration.ofDays(7);
    private static final int WALLETS = 3;
    private static final int MAX_AMOUNT = 500;
    private static final long OPENING_TOP_UP = 2_000;
    private static final String FINAL_STATUS_LABEL = "final status of every hold";

    private static final DataSource DATA_SOURCE = TestPostgres.dataSource();

    private final JdbcClient jdbc = JdbcClient.create(DATA_SOURCE);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE));
    private final TestClock clock = new TestClock();
    private final Ledger ledger = new Ledger(new LedgerRepository(jdbc),
            new Outbox(new OutboxRepository(jdbc), JsonMapper.builder().findAndAddModules()
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build()));
    private final WalletRepository walletRepository = new WalletRepository(jdbc);
    private final Wallets wallets = new Wallets(walletRepository, ledger);
    private final Holds holds = new Holds(new HoldRepository(jdbc), walletRepository, ledger, clock, TTL);

    private sealed interface Operation {
    }

    private record TopUp(int wallet, long amount) implements Operation {
    }

    private record Transfer(int from, int to, long amount) implements Operation {
    }

    private record Authorize(int wallet, long amount) implements Operation {
    }

    private record Capture(int holdPick, long amountPick) implements Operation {
    }

    private record Release(int holdPick) implements Operation {
    }

    private record Advance(long millis) implements Operation {
    }

    private record ExpireDue() implements Operation {
    }

    private record Snapshot(List<Long> available, List<Long> held, List<HoldStatus> holdStatuses, long entries) {
    }

    private final List<Wallet> walletList = new ArrayList<>();
    private final List<Hold> createdHolds = new ArrayList<>();
    private final List<Integer> walletOfHold = new ArrayList<>();
    private final long[] expectedTotal = new long[WALLETS];
    private final long[] captured = new long[WALLETS];

    @Property(tries = 100, shrinking = ShrinkingMode.FULL)
    void randomWalletOperationsKeepTheBooksBalanced(@ForAll("operations") List<Operation> operations) {
        walletList.clear();
        createdHolds.clear();
        walletOfHold.clear();
        Arrays.fill(expectedTotal, 0);
        Arrays.fill(captured, 0);
        for (int i = 0; i < WALLETS; i++) {
            Wallet wallet = tx.execute(s -> wallets.create("property", SAR)).wallet();
            tx.executeWithoutResult(s -> wallets.topUp(wallet.id(), sar(OPENING_TOP_UP)));
            walletList.add(wallet);
            expectedTotal[i] = OPENING_TOP_UP;
        }
        for (Operation operation : operations) {
            Snapshot before = snapshot();
            if (applyAndReportRejection(operation)) {
                assertThat(snapshot()).as("a rejected %s must change nothing", operation).isEqualTo(before);
            }
            assertInvariants(operation);
        }
        for (Hold hold : createdHolds) {
            Statistics.label(FINAL_STATUS_LABEL).collect(tx.execute(s -> holds.get(hold.id())).status());
        }
        Statistics.label(FINAL_STATUS_LABEL).coverage(coverage -> {
            coverage.check(HoldStatus.CAPTURED).count(count -> count > 0);
            coverage.check(HoldStatus.EXPIRED).count(count -> count > 0);
        });
    }

    private boolean applyAndReportRejection(Operation operation) {
        try {
            apply(operation);
            return false;
        } catch (InsufficientFundsException | HoldStateConflictException | CaptureExceedsHoldException rejected) {
            if (operation instanceof ExpireDue) {
                throw rejected;
            }
            return true;
        }
    }

    private void apply(Operation operation) {
        switch (operation) {
            case TopUp(var wallet, var amount) -> {
                tx.executeWithoutResult(s -> wallets.topUp(walletList.get(wallet).id(), sar(amount)));
                expectedTotal[wallet] += amount;
            }
            case Transfer(var from, var to, var amount) -> {
                tx.executeWithoutResult(s ->
                        wallets.transfer(walletList.get(from).id(), walletList.get(to).id(), sar(amount)));
                expectedTotal[from] -= amount;
                expectedTotal[to] += amount;
            }
            case Authorize(var wallet, var amount) -> {
                Hold hold = tx.execute(s -> holds.authorize(walletList.get(wallet).id(), sar(amount)));
                createdHolds.add(hold);
                walletOfHold.add(wallet);
            }
            case Capture(var holdPick, var amountPick) -> {
                if (createdHolds.isEmpty()) {
                    return;
                }
                int index = holdPick % createdHolds.size();
                Hold hold = createdHolds.get(index);
                long amount = (amountPick - 1) % (hold.amount().minorUnits() + 1) + 1;
                tx.executeWithoutResult(s -> holds.capture(hold.id(), sar(amount)));
                captured[walletOfHold.get(index)] += amount;
            }
            case Release(var holdPick) -> {
                if (createdHolds.isEmpty()) {
                    return;
                }
                Hold hold = createdHolds.get(holdPick % createdHolds.size());
                tx.executeWithoutResult(s -> holds.release(hold.id()));
            }
            case Advance(var millis) -> clock.advance(Duration.ofMillis(millis));
            case ExpireDue() -> {
                while (Boolean.TRUE.equals(tx.execute(s -> holds.expireOneDueHold()))) {
                }
            }
        }
    }

    private void assertInvariants(Operation after) {
        for (int i = 0; i < WALLETS; i++) {
            Wallet wallet = walletList.get(i);
            WalletBalances balances = tx.execute(s -> wallets.get(wallet.id()));
            long available = balances.available().minorUnits();
            long held = balances.held().minorUnits();
            long authorizedTotal = jdbc.sql(
                    "select coalesce(sum(amount), 0) from hold where wallet_id = ? and status = 'AUTHORIZED'")
                    .param(wallet.id()).query(Long.class).single();
            assertThat(available).as("available of wallet %d after %s", i, after).isNotNegative();
            assertThat(held).as("held of wallet %d after %s", i, after).isNotNegative();
            assertThat(held).as("held equals the sum of AUTHORIZED holds of wallet %d after %s", i, after)
                    .isEqualTo(authorizedTotal);
            assertThat(available + held + captured[i])
                    .as("available + held + captured of wallet %d after %s", i, after).isEqualTo(expectedTotal[i]);
        }
        if (after instanceof ExpireDue) {
            for (Hold hold : createdHolds) {
                Hold current = tx.execute(s -> holds.get(hold.id()));
                assertThat(current.status() == HoldStatus.AUTHORIZED && !current.expiresAt().isAfter(clock.instant()))
                        .as("hold %s is AUTHORIZED but due after ExpireDue", hold.id()).isFalse();
            }
        }
        BigDecimal globalSum = jdbc.sql("select coalesce(sum(amount), 0) from ledger_entry")
                .query(BigDecimal.class).single();
        assertThat(globalSum).as("sum of all ledger entries after %s", after).isEqualByComparingTo(BigDecimal.ZERO);
    }

    private Snapshot snapshot() {
        List<Long> available = new ArrayList<>();
        List<Long> held = new ArrayList<>();
        List<UUID> accountIds = new ArrayList<>();
        for (Wallet wallet : walletList) {
            WalletBalances balances = tx.execute(s -> wallets.get(wallet.id()));
            available.add(balances.available().minorUnits());
            held.add(balances.held().minorUnits());
            accountIds.add(wallet.availableAccountId());
            accountIds.add(wallet.heldAccountId());
        }
        List<HoldStatus> statuses = new ArrayList<>();
        for (Hold hold : createdHolds) {
            statuses.add(tx.execute(s -> holds.get(hold.id())).status());
        }
        long entries = jdbc.sql("select count(*) from ledger_entry where account_id = any(?)")
                .param(accountIds.toArray(UUID[]::new)).query(Long.class).single();
        return new Snapshot(available, held, statuses, entries);
    }

    @Provide
    Arbitrary<List<Operation>> operations() {
        Arbitrary<Integer> wallet = Arbitraries.integers().between(0, WALLETS - 1);
        Arbitrary<Long> amount = Arbitraries.longs().between(1, MAX_AMOUNT).withDistribution(RandomDistribution.uniform());
        Arbitrary<Integer> pick = Arbitraries.integers().between(0, 1_000).withDistribution(RandomDistribution.uniform());
        Arbitrary<Operation> topUp = Combinators.combine(wallet, amount).as(TopUp::new);
        Arbitrary<Operation> transfer = Combinators.combine(wallet, wallet, amount)
                .filter((from, to, n) -> !from.equals(to)).as(Transfer::new);
        Arbitrary<Operation> authorize = Combinators.combine(wallet, amount).as(Authorize::new);
        Arbitrary<Operation> capture = Combinators.combine(pick, Arbitraries.longs().between(1, MAX_AMOUNT + 1)
                .withDistribution(RandomDistribution.uniform()))
                .as(Capture::new);
        Arbitrary<Operation> release = pick.map(Release::new);
        Arbitrary<Operation> advance = Arbitraries.longs().between(0, TTL.toMillis())
                .withDistribution(RandomDistribution.uniform()).map(Advance::new);
        Arbitrary<Operation> expireDue = Arbitraries.just(new ExpireDue());
        return Arbitraries.frequencyOf(
                Tuple.of(4, topUp),
                Tuple.of(2, transfer),
                Tuple.of(4, authorize),
                Tuple.of(3, capture),
                Tuple.of(2, release),
                Tuple.of(3, advance),
                Tuple.of(2, expireDue))
                .list().ofMinSize(1).ofMaxSize(40).withSizeDistribution(RandomDistribution.uniform());
    }

    private static Money sar(long minorUnits) {
        return new Money(minorUnits, SAR);
    }
}
