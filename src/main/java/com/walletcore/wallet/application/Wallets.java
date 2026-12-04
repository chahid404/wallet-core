package com.walletcore.wallet.application;

import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.walletcore.ledger.application.Ledger;
import com.walletcore.ledger.domain.LedgerEntry;
import com.walletcore.ledger.domain.Money;
import com.walletcore.ledger.domain.Posting;
import com.walletcore.wallet.domain.CurrencyMismatchException;
import com.walletcore.wallet.domain.SameWalletTransferException;
import com.walletcore.wallet.domain.UnsupportedCurrencyException;
import com.walletcore.wallet.domain.Wallet;
import com.walletcore.wallet.domain.WalletNotFoundException;
import com.walletcore.wallet.infrastructure.WalletRepository;

@Service
public class Wallets {

    private static final Currency ONLY_SUPPORTED_CURRENCY = Currency.getInstance("SAR");
    private static final String FUNDING_ACCOUNT_CODE = "FUNDING";
    private static final String TOP_UP_TYPE = "TOP_UP";
    private static final String TRANSFER_TYPE = "TRANSFER";
    public static final int MIN_STATEMENT_PAGE_SIZE = 1;
    public static final int MAX_STATEMENT_PAGE_SIZE = 100;

    private final WalletRepository walletRepository;
    private final Ledger ledger;

    public Wallets(WalletRepository walletRepository, Ledger ledger) {
        this.walletRepository = walletRepository;
        this.ledger = ledger;
    }

    @Transactional
    public WalletBalances create(String ownerRef, Currency currency) {
        if (!ONLY_SUPPORTED_CURRENCY.equals(currency)) {
            throw new UnsupportedCurrencyException(currency);
        }
        UUID availableAccountId = ledger.openAccount(currency);
        UUID heldAccountId = ledger.openAccount(currency);
        Wallet wallet = walletRepository.insert(UUID.randomUUID(), ownerRef, currency, availableAccountId, heldAccountId);
        Money zero = new Money(0, currency);
        return new WalletBalances(wallet, zero, zero);
    }

    @Transactional(readOnly = true)
    public WalletBalances get(UUID walletId) {
        Wallet wallet = findOrThrow(walletId);
        Map<UUID, Money> balances = ledger.balances(List.of(wallet.availableAccountId(), wallet.heldAccountId()));
        return new WalletBalances(wallet,
                balances.get(wallet.availableAccountId()),
                balances.get(wallet.heldAccountId()));
    }

    @Transactional(readOnly = true)
    public StatementPage statement(UUID walletId, Long beforeEntryId, int limit) {
        requirePageSizeInRange(limit);
        Wallet wallet = findOrThrow(walletId);
        List<LedgerEntry> entriesPlusOneLookahead =
                ledger.entries(wallet.availableAccountId(), beforeEntryId, limit + 1);
        boolean hasFurtherPage = entriesPlusOneLookahead.size() > limit;
        int pageSize = Math.min(limit, entriesPlusOneLookahead.size());
        List<LedgerEntry> pageEntries = entriesPlusOneLookahead.subList(0, pageSize);
        Long nextBeforeEntryId = hasFurtherPage ? pageEntries.get(limit - 1).id() : null;
        return new StatementPage(pageEntries, nextBeforeEntryId);
    }

    @Transactional
    public UUID topUp(UUID walletId, Money amount) {
        Wallet wallet = findOrThrow(walletId);
        requireCurrencyMatch(wallet, amount);
        requirePositive(amount);
        UUID fundingAccountId = ledger.systemAccount(FUNDING_ACCOUNT_CODE, wallet.currency());
        return ledger.post(TOP_UP_TYPE, List.of(
                new Posting(fundingAccountId, amount.negate()),
                new Posting(wallet.availableAccountId(), amount)));
    }

    @Transactional
    public UUID transfer(UUID sourceWalletId, UUID destinationWalletId, Money amount) {
        Wallet source = findOrThrow(sourceWalletId);
        Wallet destination = findOrThrow(destinationWalletId);
        if (sourceWalletId.equals(destinationWalletId)) {
            throw new SameWalletTransferException(sourceWalletId);
        }
        requireCurrencyMatch(source, amount);
        requireCurrencyMatch(destination, amount);
        requirePositive(amount);
        return ledger.post(TRANSFER_TYPE, List.of(
                new Posting(source.availableAccountId(), amount.negate()),
                new Posting(destination.availableAccountId(), amount)));
    }

    private Wallet findOrThrow(UUID walletId) {
        return walletRepository.find(walletId).orElseThrow(() -> new WalletNotFoundException(walletId));
    }

    private static void requireCurrencyMatch(Wallet wallet, Money amount) {
        if (!wallet.currency().equals(amount.currency())) {
            throw new CurrencyMismatchException(wallet.id(), wallet.currency(), amount.currency());
        }
    }

    private static void requirePageSizeInRange(int limit) {
        if (limit < MIN_STATEMENT_PAGE_SIZE || limit > MAX_STATEMENT_PAGE_SIZE) {
            throw new IllegalArgumentException("Limit must be between "
                    + MIN_STATEMENT_PAGE_SIZE + " and " + MAX_STATEMENT_PAGE_SIZE);
        }
    }

    private static void requirePositive(Money amount) {
        if (amount.minorUnits() <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero");
        }
    }
}
