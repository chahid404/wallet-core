package com.walletcore.wallet.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import com.walletcore.TestPostgres;

@SpringBootTest
@Import(TestPostgres.Config.class)
@Transactional
class HoldSchemaTest {

    private static final String CHECK_VIOLATION = "23514";
    private static final String FOREIGN_KEY_VIOLATION = "23503";

    @Autowired
    JdbcClient jdbc;

    @Test
    void acceptsAnAuthorizedHold() {
        insertHold(newWallet(), 100, 0, "AUTHORIZED");
    }

    @Test
    void acceptsACapturedHoldWithAPartialCapture() {
        insertHold(newWallet(), 100, 40, "CAPTURED");
    }

    @Test
    void rejectsZeroAmount() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION, () -> insertHold(wallet, 0, 0, "AUTHORIZED"));
    }

    @Test
    void rejectsCapturedAmountAboveAmount() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION, () -> insertHold(wallet, 100, 101, "CAPTURED"));
    }

    @Test
    void rejectsUnknownStatus() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION, () -> insertHold(wallet, 100, 0, "PENDING"));
    }

    @Test
    void rejectsCapturedStatusWithZeroCapturedAmount() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION, () -> insertHold(wallet, 100, 0, "CAPTURED"));
    }

    @Test
    void rejectsReleasedStatusWithCapturedAmount() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION, () -> insertHold(wallet, 100, 1, "RELEASED"));
    }

    @Test
    void rejectsAHoldThatExpiresBeforeItIsCreated() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION, () -> jdbc.sql("""
                insert into hold (id, wallet_id, amount, captured_amount, status, expires_at, created_at, updated_at)
                values (?, ?, 100, 0, 'AUTHORIZED', now(), now(), now())""")
                .params(UUID.randomUUID(), wallet).update());
    }

    @Test
    void rejectsUnknownWallet() {
        assertSqlState(FOREIGN_KEY_VIOLATION, () -> insertHold(UUID.randomUUID(), 100, 0, "AUTHORIZED"));
    }

    private static void assertSqlState(String expected, Runnable insert) {
        assertThatThrownBy(insert::run)
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo(expected));
    }

    private UUID newWallet() {
        UUID available = newAccount();
        UUID held = newAccount();
        UUID walletId = UUID.randomUUID();
        jdbc.sql("""
                insert into wallet (id, owner_ref, currency, available_account_id, held_account_id)
                values (?, 'owner', 'SAR', ?, ?)""")
                .params(walletId, available, held).update();
        return walletId;
    }

    private UUID newAccount() {
        UUID id = UUID.randomUUID();
        jdbc.sql("insert into account (id, currency) values (?, 'SAR')").param(id).update();
        return id;
    }

    private void insertHold(UUID walletId, long amount, long capturedAmount, String status) {
        jdbc.sql("""
                insert into hold (id, wallet_id, amount, captured_amount, status, expires_at, created_at, updated_at)
                values (?, ?, ?, ?, ?, now() + interval '1 day', now(), now())""")
                .params(UUID.randomUUID(), walletId, amount, capturedAmount, status).update();
    }
}
