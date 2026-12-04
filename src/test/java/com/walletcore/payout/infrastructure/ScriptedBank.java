package com.walletcore.payout.infrastructure;

import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.walletcore.ledger.domain.Money;
import com.walletcore.payout.domain.BankPaymentStatus;
import com.walletcore.payout.domain.BankSubmitOutcome;
import com.walletcore.payout.domain.BankTimeoutException;

public class ScriptedBank implements BankClient {

    private static final long WAIT_TIMEOUT_SECONDS = 60;

    private final Map<UUID, ReferenceScript> scriptsByReference = new ConcurrentHashMap<>();

    @Override
    public BankSubmitOutcome submit(UUID reference, Money amount, String destination) {
        ReferenceScript script = script(reference);
        script.submits.add(new Submit(amount, destination, TransactionSynchronizationManager.isActualTransactionActive()));
        Supplier<BankSubmitOutcome> step = script.submitSteps.poll();
        return step == null ? BankSubmitOutcome.ACCEPTED : step.get();
    }

    @Override
    public BankPaymentStatus status(UUID reference) {
        ReferenceScript script = script(reference);
        script.transactionActiveDuringStatusCalls.add(TransactionSynchronizationManager.isActualTransactionActive());
        return script.statusAnswer.get();
    }

    public void scriptSubmits(UUID reference, BankSubmitOutcome... outcomes) {
        for (BankSubmitOutcome outcome : outcomes) {
            script(reference).submitSteps.add(() -> outcome);
        }
    }

    public void scriptSubmitTimeout(UUID reference) {
        script(reference).submitSteps.add(() -> {
            throw new BankTimeoutException(reference);
        });
    }

    public BlockedSubmit scriptBlockedSubmit(UUID reference) {
        BlockedSubmit blocked = new BlockedSubmit();
        script(reference).submitSteps.add(blocked);
        return blocked;
    }

    public void scriptStatus(UUID reference, BankPaymentStatus status) {
        script(reference).statusAnswer = () -> status;
    }

    public void scriptStatusTimeout(UUID reference) {
        script(reference).statusAnswer = () -> {
            throw new BankTimeoutException(reference);
        };
    }

    public int submitCalls(UUID reference) {
        return script(reference).submits.size();
    }

    public int statusCalls(UUID reference) {
        return script(reference).transactionActiveDuringStatusCalls.size();
    }

    public List<Submit> submits(UUID reference) {
        return List.copyOf(script(reference).submits);
    }

    public List<Boolean> transactionActiveDuringSubmits(UUID reference) {
        return script(reference).submits.stream().map(Submit::transactionActive).toList();
    }

    public List<Boolean> transactionActiveDuringStatusCalls(UUID reference) {
        return List.copyOf(script(reference).transactionActiveDuringStatusCalls);
    }

    private ReferenceScript script(UUID reference) {
        return scriptsByReference.computeIfAbsent(reference, key -> new ReferenceScript());
    }

    public record Submit(Money amount, String destination, boolean transactionActive) {
    }

    private static final class ReferenceScript {

        private final Queue<Supplier<BankSubmitOutcome>> submitSteps = new ConcurrentLinkedQueue<>();
        private final List<Submit> submits = new CopyOnWriteArrayList<>();
        private final List<Boolean> transactionActiveDuringStatusCalls = new CopyOnWriteArrayList<>();
        private volatile Supplier<BankPaymentStatus> statusAnswer = () -> BankPaymentStatus.PENDING;
    }

    public static final class BlockedSubmit implements Supplier<BankSubmitOutcome> {

        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private volatile BankSubmitOutcome answer;

        @Override
        public BankSubmitOutcome get() {
            entered.countDown();
            awaitWithTimeout(released, "release of the blocked submit");
            return answer;
        }

        public void awaitEntered() {
            awaitWithTimeout(entered, "the blocked submit to be entered");
        }

        public void release(BankSubmitOutcome answer) {
            this.answer = answer;
            released.countDown();
        }

        private static void awaitWithTimeout(CountDownLatch latch, String what) {
            try {
                if (!latch.await(WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting for " + what);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for " + what, interrupted);
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Config {

        @Bean
        @Primary
        ScriptedBank scriptedBank() {
            return new ScriptedBank();
        }
    }
}
