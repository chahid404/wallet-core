package com.walletcore.wallet.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Currency;
import java.util.List;
import java.util.UUID;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.walletcore.TestPostgres;
import com.walletcore.ledger.domain.InsufficientFundsException;
import com.walletcore.ledger.domain.LedgerEntry;
import com.walletcore.ledger.domain.Money;
import com.walletcore.wallet.domain.CurrencyMismatchException;
import com.walletcore.wallet.domain.SameWalletTransferException;
import com.walletcore.wallet.domain.UnsupportedCurrencyException;
import com.walletcore.wallet.domain.Wallet;
import com.walletcore.wallet.domain.WalletNotFoundException;

@SpringBootTest
@Import(TestPostgres.Config.class)
class WalletsTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final Currency USD = Currency.getInstance("USD");

    @Autowired
    Wallets wallets;

    @Autowired
    JdbcClient jdbc;

    @Test
    void createOpensAWalletWithZeroBalances() {
        Wallet wallet = wallets.create("owner-1", SAR).wallet();

        WalletBalances balances = wallets.get(wallet.id());

        assertThat(balances.available()).isEqualTo(sar(0));
        assertThat(balances.held()).isEqualTo(sar(0));
        assertThat(balances.wallet().ownerRef()).isEqualTo("owner-1");
        assertThat(balances.wallet().createdAt()).isNotNull();
        assertThat(wallet.availableAccountId()).isNotEqualTo(wallet.heldAccountId());
    }

    @Test
    void createRejectsUnsupportedCurrency() {
        assertThatThrownBy(() -> wallets.create("owner-2", USD).wallet())
                .isInstanceOf(UnsupportedCurrencyException.class);
    }

    @Test
    void topUpCreditsAvailable() {
        Wallet wallet = wallets.create("owner-3", SAR).wallet();

        wallets.topUp(wallet.id(), sar(1050));

        WalletBalances balances = wallets.get(wallet.id());
        assertThat(balances.available()).isEqualTo(sar(1050));
        assertThat(balances.held()).isEqualTo(sar(0));
    }

    @Test
    void transferMovesAvailableFunds() {
        Wallet a = fundedWallet(1000);
        Wallet b = wallets.create("b", SAR).wallet();

        wallets.transfer(a.id(), b.id(), sar(300));

        assertThat(wallets.get(a.id()).available()).isEqualTo(sar(700));
        assertThat(wallets.get(b.id()).available()).isEqualTo(sar(300));
    }

    @Test
    void transferRejectsOverdraftAndChangesNothing() {
        Wallet a = fundedWallet(100);
        Wallet b = wallets.create("b", SAR).wallet();

        assertThatThrownBy(() -> wallets.transfer(a.id(), b.id(), sar(101)))
                .isInstanceOf(InsufficientFundsException.class);

        assertThat(wallets.get(a.id()).available()).isEqualTo(sar(100));
        assertThat(wallets.get(b.id()).available()).isEqualTo(sar(0));
    }

    @Test
    void transferToTheSameWalletIsRejected() {
        Wallet a = fundedWallet(100);

        assertThatThrownBy(() -> wallets.transfer(a.id(), a.id(), sar(10)))
                .isInstanceOf(SameWalletTransferException.class);

        assertThat(wallets.get(a.id()).available()).isEqualTo(sar(100));
    }

    @Test
    void topUpRejectsAnotherCurrency() {
        Wallet wallet = wallets.create("owner-4", SAR).wallet();

        assertThatThrownBy(() -> wallets.topUp(wallet.id(), new Money(500, USD)))
                .isInstanceOf(CurrencyMismatchException.class);

        assertThat(wallets.get(wallet.id()).available()).isEqualTo(sar(0));
    }

    @Test
    void unknownWalletIsReported() {
        UUID unknown = UUID.randomUUID();
        Wallet known = wallets.create("owner-5", SAR).wallet();

        assertNotFound(unknown, () -> wallets.get(unknown));
        assertNotFound(unknown, () -> wallets.topUp(unknown, sar(10)));
        assertNotFound(unknown, () -> wallets.transfer(unknown, known.id(), sar(10)));
        assertNotFound(unknown, () -> wallets.transfer(known.id(), unknown, sar(10)));
    }

    @Test
    void nonPositiveAmountIsRejected() {
        Wallet wallet = wallets.create("owner-6", SAR).wallet();

        assertThatThrownBy(() -> wallets.topUp(wallet.id(), sar(0))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wallets.topUp(wallet.id(), sar(-5))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void transferRejectsNonPositiveAmountAndChangesNothing() {
        Wallet a = fundedWallet(100);
        Wallet b = fundedWallet(100);

        assertThatThrownBy(() -> wallets.transfer(a.id(), b.id(), sar(-5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wallets.transfer(a.id(), b.id(), sar(0)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(wallets.get(a.id()).available()).isEqualTo(sar(100));
        assertThat(wallets.get(b.id()).available()).isEqualTo(sar(100));
    }

    @Test
    void eachWriteIsOneLedgerTransaction() {
        Wallet a = wallets.create("a", SAR).wallet();
        Wallet b = wallets.create("b", SAR).wallet();

        UUID topUpId = wallets.topUp(a.id(), sar(100));
        UUID transferId = wallets.transfer(a.id(), b.id(), sar(40));

        List<UUID> transactionIds = jdbc.sql("""
                select distinct transaction_id from ledger_entry where account_id in (?, ?)""")
                .params(a.availableAccountId(), b.availableAccountId())
                .query(UUID.class).list();
        assertThat(transactionIds).containsExactlyInAnyOrder(topUpId, transferId);
    }

    @Test
    void statementWalksAllEntriesInPagesWithoutGapsOrRepeats() {
        Wallet wallet = wallets.create("statement", SAR).wallet();
        for (long amount = 1; amount <= 7; amount++) {
            wallets.topUp(wallet.id(), sar(amount));
        }

        StatementPage first = wallets.statement(wallet.id(), null, 3);
        StatementPage second = wallets.statement(wallet.id(), first.nextBeforeEntryId(), 3);
        StatementPage third = wallets.statement(wallet.id(), second.nextBeforeEntryId(), 3);

        assertThat(first.entries()).extracting(LedgerEntry::amount).containsExactly(sar(7), sar(6), sar(5));
        assertThat(second.entries()).extracting(LedgerEntry::amount).containsExactly(sar(4), sar(3), sar(2));
        assertThat(third.entries()).extracting(LedgerEntry::amount).containsExactly(sar(1));
        assertThat(first.nextBeforeEntryId()).isEqualTo(first.entries().get(2).id());
        assertThat(second.nextBeforeEntryId()).isEqualTo(second.entries().get(2).id());
        assertThat(third.nextBeforeEntryId()).isNull();
    }

    @Test
    void statementOfExactlyOnePageHasNoNextCursor() {
        Wallet wallet = wallets.create("one-page", SAR).wallet();
        wallets.topUp(wallet.id(), sar(1));
        wallets.topUp(wallet.id(), sar(2));
        wallets.topUp(wallet.id(), sar(3));

        StatementPage page = wallets.statement(wallet.id(), null, 3);

        assertThat(page.entries()).hasSize(3);
        assertThat(page.nextBeforeEntryId()).isNull();
    }

    @Test
    void statementShowsDebitsAsNegativeAndCreditsAsPositive() {
        Wallet a = fundedWallet(1000);
        Wallet b = wallets.create("b", SAR).wallet();
        wallets.transfer(a.id(), b.id(), sar(300));

        LedgerEntry debit = wallets.statement(a.id(), null, 1).entries().get(0);
        LedgerEntry credit = wallets.statement(b.id(), null, 1).entries().get(0);

        assertThat(debit.amount()).isEqualTo(sar(-300));
        assertThat(debit.type()).isEqualTo("TRANSFER");
        assertThat(credit.amount()).isEqualTo(sar(300));
        assertThat(credit.type()).isEqualTo("TRANSFER");
    }

    @Test
    void statementOfANewWalletIsEmpty() {
        Wallet wallet = wallets.create("empty", SAR).wallet();

        StatementPage page = wallets.statement(wallet.id(), null, 10);

        assertThat(page.entries()).isEmpty();
        assertThat(page.nextBeforeEntryId()).isNull();
    }

    @Test
    void statementRejectsLimitOutOfRange() {
        Wallet wallet = wallets.create("limits", SAR).wallet();

        assertThatThrownBy(() -> wallets.statement(wallet.id(), null, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wallets.statement(wallet.id(), null, 101))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void statementOfUnknownWalletIsReported() {
        UUID unknown = UUID.randomUUID();

        assertNotFound(unknown, () -> wallets.statement(unknown, null, 10));
    }

    private static void assertNotFound(UUID expectedWalletId, ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOfSatisfying(WalletNotFoundException.class,
                        e -> assertThat(e.walletId()).isEqualTo(expectedWalletId));
    }

    private Wallet fundedWallet(long minorUnits) {
        Wallet wallet = wallets.create("funded", SAR).wallet();
        wallets.topUp(wallet.id(), sar(minorUnits));
        return wallet;
    }

    private static Money sar(long minorUnits) {
        return new Money(minorUnits, SAR);
    }
}
