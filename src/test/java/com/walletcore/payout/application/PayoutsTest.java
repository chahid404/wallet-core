package com.walletcore.payout.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.walletcore.TestPostgres;
import com.walletcore.ledger.domain.InsufficientFundsException;
import com.walletcore.ledger.domain.Money;
import com.walletcore.payout.domain.BankSubmitOutcome;
import com.walletcore.payout.domain.Payout;
import com.walletcore.payout.domain.PayoutNotFoundException;
import com.walletcore.payout.domain.PayoutStateConflictException;
import com.walletcore.payout.domain.PayoutStatus;
import com.walletcore.payout.infrastructure.ScriptedBank;
import com.walletcore.wallet.application.Wallets;
import com.walletcore.wallet.domain.CurrencyMismatchException;
import com.walletcore.wallet.domain.Wallet;
import com.walletcore.wallet.domain.WalletNotFoundException;

import io.micrometer.core.instrument.MeterRegistry;

@SpringBootTest
@Import({TestPostgres.Config.class, ScriptedBank.Config.class})
class PayoutsTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final Currency USD = Currency.getInstance("USD");
    private static final long TIMEOUT_SECONDS = 60;
    private static final int PARALLEL_REQUESTS = 200;
    private static final long PARALLEL_AMOUNT = 25;
    private static final long PARALLEL_FUNDS = 3000;
    private static final int PARALLEL_REVERSAL_ROUNDS = 50;
    private static final int MAX_DRAIN_CALLS = 10_000;

    @Autowired
    Payouts payouts;

    @Autowired
    PayoutProcessor processor;

    @Autowired
    ScriptedBank bank;

    @Autowired
    Wallets wallets;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    MeterRegistry meters;

    @Test
    void aRequestMovesTheMoneyOutOfTheWallet() {
        Wallet wallet = fundedWallet(1000);
        double requestedBefore = requestedCount();

        Payout payout = payouts.request(wallet.id(), sar(300), "IBAN-1");

        assertThat(payout.status()).isEqualTo(PayoutStatus.REQUESTED);
        assertThat(payout.attempts()).isZero();
        assertThat(payout.nextActionAt()).isEqualTo(payout.createdAt());
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(700));
        UUID transactionId = jdbc.sql("""
                select t.id from ledger_transaction t join ledger_entry e on e.transaction_id = t.id
                where t.type = 'PAYOUT_REQUEST' and e.account_id = ?""")
                .param(wallet.availableAccountId()).query(UUID.class).single();
        assertThat(entryAmounts(transactionId, wallet.availableAccountId())).containsExactly(-300L);
        assertThat(entryAmounts(transactionId, payoutClearingAccount())).containsExactly(300L);
        assertThat(jdbc.sql("select count(*) from ledger_entry where transaction_id = ?")
                .param(transactionId).query(Long.class).single()).isEqualTo(2L);
        assertThat(requestedCount() - requestedBefore).isEqualTo(1.0);
        assertThat(payouts.get(payout.id())).isEqualTo(payout);
    }

    @Test
    void aRequestWithoutFundsLeavesNoPayoutBehind() {
        Wallet wallet = fundedWallet(1000);
        double requestedBefore = requestedCount();

        assertThatThrownBy(() -> payouts.request(wallet.id(), sar(1001), "IBAN-1"))
                .isInstanceOf(InsufficientFundsException.class);

        assertThat(requestedCount() - requestedBefore).isZero();
        assertThat(payoutCount(wallet)).isZero();
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(1000));
    }

    @Test
    void aRequestInAnotherCurrencyIsRejected() {
        Wallet wallet = fundedWallet(1000);

        assertThatThrownBy(() -> payouts.request(wallet.id(), new Money(100, USD), "IBAN-1"))
                .isInstanceOf(CurrencyMismatchException.class);

        assertThat(payoutCount(wallet)).isZero();
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(1000));
    }

    @Test
    void aRequestOnAnUnknownWalletIsRejected() {
        UUID unknown = UUID.randomUUID();

        assertThatThrownBy(() -> payouts.request(unknown, sar(100), "IBAN-1"))
                .isInstanceOfSatisfying(WalletNotFoundException.class,
                        e -> assertThat(e.walletId()).isEqualTo(unknown));
    }

    @Test
    void anUnknownPayoutIsNotFound() {
        UUID unknown = UUID.randomUUID();

        assertThatThrownBy(() -> payouts.get(unknown))
                .isInstanceOfSatisfying(PayoutNotFoundException.class,
                        e -> assertThat(e.payoutId()).isEqualTo(unknown));
    }

    @Test
    void twoHundredParallelRequestsNeverOverdraw() throws Exception {
        Wallet wallet = fundedWallet(PARALLEL_FUNDS);
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Future<?>> done = new ArrayList<>();
            for (int i = 0; i < PARALLEL_REQUESTS; i++) {
                done.add(pool.submit(() -> {
                    try {
                        if (!start.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("start signal not received");
                        }
                        payouts.request(wallet.id(), sar(PARALLEL_AMOUNT), "IBAN-1");
                    } catch (Throwable failure) {
                        failures.add(failure);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : done) {
                future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        long expectedSuccesses = PARALLEL_FUNDS / PARALLEL_AMOUNT;
        assertThat(failures).as("failures: %s", failures).hasSize((int) (PARALLEL_REQUESTS - expectedSuccesses))
                .allSatisfy(failure -> assertThat(failure).isInstanceOf(InsufficientFundsException.class));
        assertThat(payoutCount(wallet)).isEqualTo(expectedSuccesses);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(0));
    }

    @Test
    void aSettledPayoutCanBeReversedAndTheMoneyReturns() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), "IBAN-1");
        drain();
        double reversedBefore = transitions(PayoutStatus.REVERSED);

        Payout reversed = payouts.reverse(payout.id());

        assertThat(reversed.status()).isEqualTo(PayoutStatus.REVERSED);
        assertThat(reversed.nextActionAt()).isNull();
        assertThat(payouts.get(payout.id())).isEqualTo(reversed);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(1000));
        List<Map<String, Object>> entries = availableEntries(wallet);
        assertThat(entries.get(entries.size() - 1)).containsEntry("amount", 300L)
                .containsEntry("type", "PAYOUT_REVERSAL");
        UUID reversalId = jdbc.sql("""
                select t.id from ledger_transaction t join ledger_entry e on e.transaction_id = t.id
                where t.type = 'PAYOUT_REVERSAL' and e.account_id = ?""")
                .param(wallet.availableAccountId()).query(UUID.class).single();
        assertThat(entryAmounts(reversalId, bankAccount())).containsExactly(-300L);
        assertThat(transitions(PayoutStatus.REVERSED) - reversedBefore).isEqualTo(1.0);
    }

    @ParameterizedTest
    @EnumSource(value = PayoutStatus.class, names = {"REQUESTED", "PROCESSING", "FAILED", "REVERSED"})
    void onlyASettledPayoutCanBeReversed(PayoutStatus status) {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payoutIn(status, wallet);
        Money availableBefore = wallets.get(wallet.id()).available();
        List<Map<String, Object>> entriesBefore = availableEntries(wallet);
        Payout before = payouts.get(payout.id());

        assertThatThrownBy(() -> payouts.reverse(payout.id()))
                .isInstanceOfSatisfying(PayoutStateConflictException.class,
                        e -> assertThat(e.status()).isEqualTo(status));

        assertThat(payouts.get(payout.id())).isEqualTo(before);
        assertThat(wallets.get(wallet.id()).available()).isEqualTo(availableBefore);
        assertThat(availableEntries(wallet)).isEqualTo(entriesBefore);
    }

    @Test
    void twoParallelReversalsMoveTheMoneyOnce() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < PARALLEL_REVERSAL_ROUNDS; round++) {
                Wallet wallet = fundedWallet(1000);
                Payout payout = payouts.request(wallet.id(), sar(300), "IBAN-1");
                drain();
                CyclicBarrier bothReady = new CyclicBarrier(2);
                Callable<Throwable> reversal = () -> {
                    bothReady.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    try {
                        payouts.reverse(payout.id());
                        return null;
                    } catch (Throwable failure) {
                        return failure;
                    }
                };
                List<Future<Throwable>> done = pool.invokeAll(List.of(reversal, reversal), TIMEOUT_SECONDS, TimeUnit.SECONDS);
                List<Throwable> results = new ArrayList<>();
                for (Future<Throwable> future : done) {
                    results.add(future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                }

                assertThat(results).as("results of round %d", round)
                        .filteredOn(result -> result == null).hasSize(1);
                assertThat(results).filteredOn(result -> result != null).singleElement()
                        .isInstanceOf(PayoutStateConflictException.class);
                assertThat(wallets.get(wallet.id()).available()).as("available in round %d", round)
                        .isEqualTo(sar(1000));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void reversingAnUnknownPayoutIsNotFound() {
        UUID unknown = UUID.randomUUID();

        assertThatThrownBy(() -> payouts.reverse(unknown))
                .isInstanceOfSatisfying(PayoutNotFoundException.class,
                        e -> assertThat(e.payoutId()).isEqualTo(unknown));
    }

    private Payout payoutIn(PayoutStatus status, Wallet wallet) {
        Payout payout = payouts.request(wallet.id(), sar(300), "IBAN-1");
        switch (status) {
            case PROCESSING -> bank.scriptSubmitTimeout(payout.id());
            case FAILED -> bank.scriptSubmits(payout.id(), BankSubmitOutcome.REJECTED);
            default -> { }
        }
        if (status != PayoutStatus.REQUESTED) {
            drain();
        }
        if (status == PayoutStatus.REVERSED) {
            payouts.reverse(payout.id());
        }
        return payout;
    }

    private void drain() {
        int calls = 0;
        while (processor.processOneDuePayout()) {
            assertThat(++calls).as("calls to the worker").isLessThanOrEqualTo(MAX_DRAIN_CALLS);
        }
    }

    private List<Map<String, Object>> availableEntries(Wallet wallet) {
        return jdbc.sql("""
                select e.amount, t.type from ledger_entry e join ledger_transaction t on t.id = e.transaction_id
                where e.account_id = ? order by e.id""")
                .param(wallet.availableAccountId()).query().listOfRows();
    }

    private UUID bankAccount() {
        return jdbc.sql("select id from account where system_code = 'BANK' and currency = 'SAR'")
                .query(UUID.class).single();
    }

    private double transitions(PayoutStatus status) {
        return meters.counter("payout.transitions", "status", status.name()).count();
    }

    private List<Long> entryAmounts(UUID transactionId, UUID accountId) {
        return jdbc.sql("select amount from ledger_entry where transaction_id = ? and account_id = ?")
                .params(transactionId, accountId).query(Long.class).list();
    }

    private UUID payoutClearingAccount() {
        return jdbc.sql("select id from account where system_code = 'PAYOUT_CLEARING' and currency = 'SAR'")
                .query(UUID.class).single();
    }

    private double requestedCount() {
        return meters.counter("payout.transitions", "status", PayoutStatus.REQUESTED.name()).count();
    }

    private long payoutCount(Wallet wallet) {
        return jdbc.sql("select count(*) from payout where wallet_id = ?")
                .param(wallet.id()).query(Long.class).single();
    }

    private Wallet fundedWallet(long minorUnits) {
        Wallet wallet = wallets.create("holder", SAR).wallet();
        wallets.topUp(wallet.id(), sar(minorUnits));
        return wallet;
    }

    private static Money sar(long minorUnits) {
        return new Money(minorUnits, SAR);
    }
}
