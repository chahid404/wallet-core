package com.walletcore.payout.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.walletcore.TestClock;
import com.walletcore.TestPostgres;
import com.walletcore.ledger.domain.InsufficientFundsException;
import com.walletcore.ledger.domain.Money;
import com.walletcore.payout.domain.BankPaymentStatus;
import com.walletcore.payout.domain.BankSubmitOutcome;
import com.walletcore.payout.domain.Payout;
import com.walletcore.payout.domain.PayoutStatus;
import com.walletcore.payout.domain.PayoutStatusChanged;
import com.walletcore.payout.infrastructure.ScriptedBank;
import com.walletcore.wallet.application.Wallets;
import com.walletcore.wallet.domain.Wallet;

@SpringBootTest
@Import({TestPostgres.Config.class, ScriptedBank.Config.class})
class PayoutEventsTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final String DESTINATION = "IBAN-1";
    private static final Duration RECONCILIATION_THRESHOLD = Duration.ofMinutes(2);
    private static final Duration LONGER_THAN_FIRST_BACKOFF = Duration.ofSeconds(3);
    private static final Duration LONGER_THAN_ANY_BACKOFF = Duration.ofMinutes(6);
    private static final long SMALLEST_UNIQUE_AMOUNT = 100_000;
    private static final long LARGEST_UNIQUE_AMOUNT = 1_000_000_000;
    private static final int MAX_LOOP_CALLS = 10_000;
    private static final long TIMEOUT_SECONDS = 60;

    @Autowired
    Payouts payouts;

    @Autowired
    PayoutProcessor processor;

    @Autowired
    Wallets wallets;

    @Autowired
    ScriptedBank bank;

    @Autowired
    TestClock clock;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ObjectMapper objectMapper;

    private final ExecutorService otherThreads = Executors.newCachedThreadPool();

    @AfterEach
    void stopOtherThreads() {
        otherThreads.shutdownNow();
    }

    @Test
    void aSettledPayoutWritesItsThreeTransitionsInOrder() {
        long amount = uniqueAmount();
        Wallet wallet = fundedWallet(amount);
        Payout payout = payouts.request(wallet.id(), sar(amount), DESTINATION);

        drain();

        assertThat(eventsOf(payout.id())).containsExactly(
                "null->REQUESTED", "REQUESTED->PROCESSING", "PROCESSING->SETTLED");
        JsonNode first = payloadsOf(payout.id()).get(0);
        assertThat(first.get("payoutId").asText()).isEqualTo(payout.id().toString());
        assertThat(first.get("oldStatus").isNull()).isTrue();
        assertThat(first.get("newStatus").asText()).isEqualTo("REQUESTED");
        assertThat(first.get("amount").asLong()).isEqualTo(amount);
        assertThat(first.get("currency").asText()).isEqualTo("SAR");
    }

    @Test
    void aRetryAndARefundAreEvents() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmits(payout.id(), BankSubmitOutcome.NOT_PROCESSED, BankSubmitOutcome.REJECTED);

        drain();
        clock.advance(LONGER_THAN_FIRST_BACKOFF);
        drain();

        assertThat(eventsOf(payout.id())).containsExactly(
                "null->REQUESTED", "REQUESTED->PROCESSING", "PROCESSING->REQUESTED",
                "REQUESTED->PROCESSING", "PROCESSING->FAILED");
    }

    @Test
    void aReversalIsAnEvent() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        drain();

        payouts.reverse(payout.id());

        assertThat(eventsOf(payout.id())).containsExactly(
                "null->REQUESTED", "REQUESTED->PROCESSING", "PROCESSING->SETTLED", "SETTLED->REVERSED");
    }

    @Test
    void aLatePaidAnswerOnAWaitingPayoutWritesRequestedToSettled() throws Exception {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        ScriptedBank.BlockedSubmit attemptOne = bank.scriptBlockedSubmit(payout.id());
        Future<?> lateWorker = otherThreads.submit(this::drain);
        attemptOne.awaitEntered();
        clock.advance(RECONCILIATION_THRESHOLD);
        bank.scriptStatus(payout.id(), BankPaymentStatus.NOT_FOUND);
        reconcile();
        assertThat(payouts.get(payout.id()).status()).isEqualTo(PayoutStatus.REQUESTED);

        attemptOne.release(BankSubmitOutcome.ACCEPTED);
        lateWorker.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(eventsOf(payout.id())).endsWith("REQUESTED->SETTLED");
    }

    @Test
    void aDroppedLateRejectionWritesNoEvent() throws Exception {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        ScriptedBank.BlockedSubmit attemptOne = bank.scriptBlockedSubmit(payout.id());
        Future<?> lateWorker = otherThreads.submit(this::drain);
        attemptOne.awaitEntered();
        clock.advance(RECONCILIATION_THRESHOLD);
        bank.scriptStatus(payout.id(), BankPaymentStatus.SETTLED);
        reconcile();

        attemptOne.release(BankSubmitOutcome.REJECTED);
        lateWorker.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(eventsOf(payout.id())).hasSize(3).endsWith("PROCESSING->SETTLED");
    }

    @Test
    void aDroppedLateRetryWritesNoEvent() throws Exception {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        ScriptedBank.BlockedSubmit attemptOne = bank.scriptBlockedSubmit(payout.id());
        Future<?> lateWorker = otherThreads.submit(this::drain);
        attemptOne.awaitEntered();
        clock.advance(RECONCILIATION_THRESHOLD);
        bank.scriptStatus(payout.id(), BankPaymentStatus.SETTLED);
        reconcile();

        attemptOne.release(BankSubmitOutcome.NOT_PROCESSED);
        lateWorker.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertThat(eventsOf(payout.id())).hasSize(3).endsWith("PROCESSING->SETTLED");
    }

    @Test
    void aRefusedRequestWritesNoEvent() {
        long amount = uniqueAmount();
        Wallet emptyWallet = wallets.create("holder", SAR).wallet();

        assertThatThrownBy(() -> payouts.request(emptyWallet.id(), sar(amount), DESTINATION))
                .isInstanceOf(InsufficientFundsException.class);

        Long events = jdbc.sql("""
                select count(*) from outbox_event
                where topic = ? and (payload->>'amount')::bigint = ?""")
                .params(PayoutStatusChanged.TOPIC, amount).query(Long.class).single();
        assertThat(events).isZero();
    }

    @Test
    void theLeaseOfReconciliationIsNotAnEvent() {
        Wallet wallet = fundedWallet(1000);
        Payout payout = payouts.request(wallet.id(), sar(300), DESTINATION);
        bank.scriptSubmitTimeout(payout.id());
        bank.scriptStatus(payout.id(), BankPaymentStatus.PENDING);
        drain();
        List<String> beforeTheCheck = eventsOf(payout.id());
        clock.advance(LONGER_THAN_ANY_BACKOFF);

        reconcile();

        assertThat(bank.statusCalls(payout.id())).isEqualTo(1);
        assertThat(eventsOf(payout.id())).isEqualTo(beforeTheCheck)
                .containsExactly("null->REQUESTED", "REQUESTED->PROCESSING");
    }

    private List<String> eventsOf(UUID payoutId) {
        return payloadsOf(payoutId).stream()
                .map(payload -> payload.get("oldStatus").asText("null") + "->" + payload.get("newStatus").asText())
                .toList();
    }

    private List<JsonNode> payloadsOf(UUID payoutId) {
        return jdbc.sql("""
                select payload::text from outbox_event
                where topic = ? and aggregate_id = ? order by id""")
                .params(PayoutStatusChanged.TOPIC, payoutId.toString()).query(String.class).list().stream()
                .map(this::parse).toList();
    }

    private JsonNode parse(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void drain() {
        int calls = 0;
        while (processor.processOneDuePayout()) {
            assertThat(++calls).as("calls to the worker").isLessThanOrEqualTo(MAX_LOOP_CALLS);
        }
    }

    private void reconcile() {
        int calls = 0;
        while (processor.reconcileOneStuckPayout()) {
            assertThat(++calls).as("calls to the reconciler").isLessThanOrEqualTo(MAX_LOOP_CALLS);
        }
    }

    private Wallet fundedWallet(long minorUnits) {
        Wallet wallet = wallets.create("holder", SAR).wallet();
        wallets.topUp(wallet.id(), sar(minorUnits));
        return wallet;
    }

    private static long uniqueAmount() {
        return ThreadLocalRandom.current().nextLong(SMALLEST_UNIQUE_AMOUNT, LARGEST_UNIQUE_AMOUNT);
    }

    private static Money sar(long minorUnits) {
        return new Money(minorUnits, SAR);
    }
}
