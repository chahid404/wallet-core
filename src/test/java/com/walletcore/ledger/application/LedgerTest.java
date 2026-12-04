package com.walletcore.ledger.application;

import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.function.Function.identity;
import static java.util.stream.Collectors.counting;
import static java.util.stream.Collectors.groupingBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import com.walletcore.TestPostgres;
import com.walletcore.ledger.domain.InsufficientFundsException;
import com.walletcore.ledger.domain.LedgerEntry;
import com.walletcore.ledger.domain.Money;
import com.walletcore.ledger.domain.Posting;

@SpringBootTest
@Import(TestPostgres.Config.class)
class LedgerTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final Currency USD = Currency.getInstance("USD");

    @Autowired
    Ledger ledger;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    MeterRegistry meterRegistry;

    @Test
    void postMovesMoneyBetweenWalletAccounts() {
        UUID a = open(SAR);
        UUID b = open(SAR);
        fund(a, 1000);

        post(posting(a, -300), posting(b, 300));

        assertThat(balance(a)).isEqualTo(sar(700));
        assertThat(balance(b)).isEqualTo(sar(300));
    }

    @Test
    void balancesReturnsEveryKnownAccountAndSkipsUnknownOnes() {
        UUID a = open(SAR);
        UUID b = open(SAR);
        fund(a, 40);
        UUID unknown = UUID.randomUUID();

        Map<UUID, Money> balances = tx.execute(s -> ledger.balances(List.of(a, b, unknown)));

        assertThat(balances).containsOnlyKeys(a, b).containsEntry(a, sar(40)).containsEntry(b, sar(0));
    }

    @Test
    void storedBalanceEqualsSumOfEntries() {
        UUID a = open(SAR);
        UUID b = open(SAR);
        fund(a, 1000);
        post(posting(a, -300), posting(b, 300));
        post(posting(b, -100), posting(a, 100));

        long sumOfEntries = jdbc.sql("select sum(amount) from ledger_entry where account_id = ?")
                .param(a).query(Long.class).single();

        assertThat(sumOfEntries).isEqualTo(800);
        assertThat(balance(a).minorUnits()).isEqualTo(sumOfEntries);
    }

    @Test
    void rejectsOverdraftAndWritesNothing() {
        UUID a = open(SAR);
        UUID b = open(SAR);
        fund(a, 100);

        assertThatThrownBy(() -> post(posting(a, -101), posting(b, 101)))
                .isInstanceOfSatisfying(InsufficientFundsException.class,
                        e -> assertThat(e.accountId()).isEqualTo(a));

        assertThat(balance(a)).isEqualTo(sar(100));
        assertThat(balance(b)).isEqualTo(sar(0));
        assertThat(entryCount(b)).isZero();
    }

    @Test
    void systemAccountMayGoNegative() {
        UUID a = open(SAR);

        UUID transactionId = fund(a, 500);

        assertThat(balance(a)).isEqualTo(sar(500));
        assertThat(jdbc.sql("select amount from ledger_entry where transaction_id = ? and account_id = ?")
                .params(transactionId, funding()).query(Long.class).list()).containsExactly(-500L);
    }

    @Test
    void addsUpPostingsOnTheSameAccount() {
        UUID a = open(SAR);
        UUID b = open(SAR);
        fund(a, 100);

        post(posting(a, -30), posting(a, -20), posting(b, 50));

        assertThat(balance(a)).isEqualTo(sar(50));
        assertThat(balance(b)).isEqualTo(sar(50));
    }

    @Test
    void rejectsOverdraftAcrossPostingsOnTheSameAccount() {
        UUID a = open(SAR);
        UUID b = open(SAR);
        fund(a, 40);

        assertThatThrownBy(() -> post(posting(a, -30), posting(a, -20), posting(b, 50)))
                .isInstanceOfSatisfying(InsufficientFundsException.class,
                        e -> assertThat(e.accountId()).isEqualTo(a));

        assertThat(balance(a)).isEqualTo(sar(40));
    }

    @Test
    void rejectsUnbalancedPostings() {
        UUID a = open(SAR);
        UUID b = open(SAR);
        fund(a, 100);

        assertThatThrownBy(() -> post(posting(a, -100), posting(b, 90)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsFewerThanTwoPostings() {
        UUID a = open(SAR);

        assertThatThrownBy(() -> post()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> post(posting(a, 100))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsZeroAmount() {
        UUID a = open(SAR);
        UUID b = open(SAR);

        assertThatThrownBy(() -> post(posting(a, 0), posting(b, 0)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMixedCurrencies() {
        UUID sarAccount = open(SAR);
        UUID usdAccount = open(USD);
        fund(sarAccount, 100);

        assertThatThrownBy(() -> post(posting(sarAccount, -100), new Posting(usdAccount, new Money(100, USD))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsOverflowAndWritesNothing() {
        UUID a = open(SAR);
        fund(a, Long.MAX_VALUE);

        assertThatThrownBy(() -> fund(a, 1)).isInstanceOf(ArithmeticException.class);

        assertThat(balance(a)).isEqualTo(sar(Long.MAX_VALUE));
    }

    @Test
    void rejectsUnknownAccountAndWritesNothing() {
        UUID a = open(SAR);
        fund(a, 100);

        assertThatThrownBy(() -> post(posting(UUID.randomUUID(), -10), posting(a, 10)))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThat(balance(a)).isEqualTo(sar(100));
    }

    @Test
    void postIsTimed() {
        UUID a = open(SAR);
        long before = postTimerCount();

        fund(a, 100);

        assertThat(postTimerCount()).isEqualTo(before + 1);
    }

    @Test
    void postOutsideATransactionIsRefused() {
        List<Posting> postings = List.of(posting(UUID.randomUUID(), -1), posting(UUID.randomUUID(), 1));

        assertThatThrownBy(() -> ledger.post("TEST", postings))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void parallelDebitsNeverOverdraw() throws Exception {
        UUID a = open(SAR);
        UUID b = open(SAR);
        fund(a, 10);
        CountDownLatch start = new CountDownLatch(1);
        List<String> outcomes = new ArrayList<>();

        try (ExecutorService threads = Executors.newFixedThreadPool(20)) {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                futures.add(threads.submit(() -> {
                    start.await();
                    try {
                        post(posting(a, -1), posting(b, 1));
                        return "posted";
                    } catch (InsufficientFundsException e) {
                        return "refused";
                    }
                }));
            }
            start.countDown();
            for (Future<String> future : futures) {
                outcomes.add(future.get(60, SECONDS));
            }
        }

        assertThat(outcomes.stream().collect(groupingBy(identity(), counting())))
                .isEqualTo(Map.of("posted", 10L, "refused", 10L));
        assertThat(balance(a)).isEqualTo(sar(0));
        assertThat(balance(b)).isEqualTo(sar(10));
    }

    @Test
    void entriesAreReturnedNewestFirst() {
        UUID a = open(SAR);
        UUID first = fund(a, 10);
        UUID second = fund(a, 20);
        UUID third = fund(a, 30);

        List<LedgerEntry> entries = entries(a, null, 10);

        assertThat(entries).extracting(LedgerEntry::amount).containsExactly(sar(30), sar(20), sar(10));
        assertThat(entries).extracting(LedgerEntry::transactionId).containsExactly(third, second, first);
        assertThat(entries).allSatisfy(entry -> {
            assertThat(entry.type()).isEqualTo("TEST");
            assertThat(entry.createdAt()).isNotNull();
        });
    }

    @Test
    void entriesRespectTheLimit() {
        UUID a = open(SAR);
        fund(a, 10);
        fund(a, 20);
        fund(a, 30);

        assertThat(entries(a, null, 2)).extracting(LedgerEntry::amount).containsExactly(sar(30), sar(20));
    }

    @Test
    void entriesContinueBeforeAGivenEntry() {
        UUID a = open(SAR);
        fund(a, 10);
        fund(a, 20);
        fund(a, 30);
        long secondEntryId = entries(a, null, 10).get(1).id();

        assertThat(entries(a, secondEntryId, 10)).extracting(LedgerEntry::amount).containsExactly(sar(10));
    }

    @Test
    void entriesOfAnotherAccountAreNotReturned() {
        UUID a = open(SAR);
        UUID b = open(SAR);
        fund(a, 10);
        fund(b, 99);

        assertThat(entries(a, null, 10)).extracting(LedgerEntry::amount).containsExactly(sar(10));
    }

    private List<LedgerEntry> entries(UUID account, Long beforeEntryId, int limit) {
        return tx.execute(s -> ledger.entries(account, beforeEntryId, limit));
    }

    private UUID fund(UUID account, long amount) {
        return post(posting(funding(), -amount), posting(account, amount));
    }

    private UUID post(Posting... postings) {
        return tx.execute(s -> ledger.post("TEST", List.of(postings)));
    }

    private UUID open(Currency currency) {
        return tx.execute(s -> ledger.openAccount(currency));
    }

    private UUID funding() {
        return tx.execute(s -> ledger.systemAccount("FUNDING", SAR));
    }

    private Money balance(UUID account) {
        return tx.execute(s -> ledger.balances(List.of(account)).get(account));
    }

    private long postTimerCount() {
        Timer timer = meterRegistry.find("ledger.post").tag("exception", "none").timer();
        return timer == null ? 0 : timer.count();
    }

    private long entryCount(UUID account) {
        return jdbc.sql("select count(*) from ledger_entry where account_id = ?")
                .param(account).query(Long.class).single();
    }

    private static Posting posting(UUID account, long amount) {
        return new Posting(account, sar(amount));
    }

    private static Money sar(long amount) {
        return new Money(amount, SAR);
    }
}
