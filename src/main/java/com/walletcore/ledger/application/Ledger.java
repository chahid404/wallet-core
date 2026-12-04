package com.walletcore.ledger.application;

import java.time.Instant;
import java.util.Collection;
import java.util.Currency;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import io.micrometer.core.annotation.Timed;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.walletcore.ledger.domain.InsufficientFundsException;
import com.walletcore.ledger.domain.LedgerEntry;
import com.walletcore.ledger.domain.LedgerTransactionPosted;
import com.walletcore.ledger.domain.Money;
import com.walletcore.ledger.domain.Posting;
import com.walletcore.ledger.infrastructure.LedgerRepository;
import com.walletcore.outbox.application.Outbox;

@Transactional(propagation = Propagation.MANDATORY)
@Service
public class Ledger {

    private final LedgerRepository repository;
    private final Outbox outbox;

    public Ledger(LedgerRepository repository, Outbox outbox) {
        this.repository = repository;
        this.outbox = outbox;
    }

    public UUID openAccount(Currency currency) {
        UUID accountId = UUID.randomUUID();
        repository.insertAccountWithZeroBalance(accountId, currency);
        return accountId;
    }

    public UUID systemAccount(String code, Currency currency) {
        return repository.findSystemAccount(code, currency)
                .orElseThrow(() -> new IllegalStateException(
                        "System account " + code + " in " + currency + " is not seeded"));
    }

    public Map<UUID, Money> balances(Collection<UUID> accountIds) {
        return repository.findBalances(accountIds);
    }

    public List<LedgerEntry> entries(UUID accountId, Long beforeEntryId, int limit) {
        return repository.findEntriesBefore(accountId, beforeEntryId, limit);
    }

    @Timed("ledger.post")
    public UUID post(String type, List<Posting> postings) {
        requireValid(postings);
        Map<UUID, Long> deltaByAccount = postings.stream()
                .collect(Collectors.toMap(Posting::accountId, p -> p.amount().minorUnits(), Math::addExact));

        Map<UUID, Long> lockedBalances = repository.lockBalancesInAccountIdOrder(deltaByAccount.keySet());
        Map<UUID, Long> newBalances = new LinkedHashMap<>();
        lockedBalances.forEach((accountId, balance) -> {
            long newBalance = Math.addExact(balance, deltaByAccount.get(accountId));
            if (newBalance < 0) {
                throw new InsufficientFundsException(accountId);
            }
            newBalances.put(accountId, newBalance);
        });

        UUID transactionId = UUID.randomUUID();
        Instant createdAt = repository.insertTransaction(transactionId, type, postings);
        newBalances.forEach(repository::updateBalance);
        outbox.append(LedgerTransactionPosted.TOPIC, transactionId.toString(),
                new LedgerTransactionPosted(transactionId, type, createdAt, entriesOf(postings)));
        return transactionId;
    }

    private static List<LedgerTransactionPosted.Entry> entriesOf(List<Posting> postings) {
        return postings.stream()
                .map(p -> new LedgerTransactionPosted.Entry(
                        p.accountId(), p.amount().minorUnits(), p.amount().currency().getCurrencyCode()))
                .toList();
    }

    private static void requireValid(List<Posting> postings) {
        if (postings.size() < 2) {
            throw new IllegalArgumentException("A ledger transaction needs at least two postings");
        }
        if (postings.stream().anyMatch(p -> p.amount().minorUnits() == 0)) {
            throw new IllegalArgumentException("A posting amount must not be zero");
        }
        Money sum = postings.stream().map(Posting::amount).reduce(Money::plus).orElseThrow();
        if (sum.minorUnits() != 0) {
            throw new IllegalArgumentException("Postings must sum to zero but sum to " + sum);
        }
    }
}
