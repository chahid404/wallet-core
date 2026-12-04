package com.walletcore.payout.infrastructure;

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
class PayoutSchemaTest {

    private static final String CHECK_VIOLATION = "23514";
    private static final String FOREIGN_KEY_VIOLATION = "23503";

    @Autowired
    JdbcClient jdbc;

    @Test
    void acceptsARequestedPayoutWithANextAction() {
        insertPayout(newWallet(), 100, "IBAN-1", "REQUESTED", null, "now()");
    }

    @Test
    void acceptsAFailedPayoutWithAReasonAndNoNextAction() {
        insertPayout(newWallet(), 100, "IBAN-1", "FAILED", "REJECTED_BY_BANK", "null");
    }

    @Test
    void rejectsAFailedPayoutWithoutAReason() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION, () -> insertPayout(wallet, 100, "IBAN-1", "FAILED", null, "null"));
    }

    @Test
    void rejectsAReasonOnASettledPayout() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION,
                () -> insertPayout(wallet, 100, "IBAN-1", "SETTLED", "REJECTED_BY_BANK", "null"));
    }

    @Test
    void rejectsAnUnknownFailureReason() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION, () -> insertPayout(wallet, 100, "IBAN-1", "FAILED", "BANK_ON_FIRE", "null"));
    }

    @Test
    void rejectsARequestedPayoutWithoutANextAction() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION, () -> insertPayout(wallet, 100, "IBAN-1", "REQUESTED", null, "null"));
    }

    @Test
    void rejectsASettledPayoutWithANextAction() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION, () -> insertPayout(wallet, 100, "IBAN-1", "SETTLED", null, "now()"));
    }

    @Test
    void rejectsZeroAmount() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION, () -> insertPayout(wallet, 0, "IBAN-1", "REQUESTED", null, "now()"));
    }

    @Test
    void rejectsNegativeAttempts() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION, () -> jdbc.sql("""
                insert into payout (id, wallet_id, amount, currency, destination, status, attempts,
                                    next_action_at, created_at, updated_at)
                values (?, ?, 100, 'SAR', 'IBAN-1', 'REQUESTED', -1, now(), now(), now())""")
                .params(UUID.randomUUID(), wallet).update());
    }

    @Test
    void rejectsUnknownStatus() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION, () -> insertPayout(wallet, 100, "IBAN-1", "PENDING", null, "null"));
    }

    @Test
    void rejectsAnEmptyDestination() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION, () -> insertPayout(wallet, 100, "", "REQUESTED", null, "now()"));
    }

    @Test
    void rejectsADestinationLongerThanSixtyFourCharacters() {
        UUID wallet = newWallet();

        assertSqlState(CHECK_VIOLATION,
                () -> insertPayout(wallet, 100, "x".repeat(65), "REQUESTED", null, "now()"));
    }

    @Test
    void acceptsADestinationOfExactlySixtyFourCharacters() {
        insertPayout(newWallet(), 100, "x".repeat(64), "REQUESTED", null, "now()");
    }

    @Test
    void rejectsUnknownWallet() {
        assertSqlState(FOREIGN_KEY_VIOLATION,
                () -> insertPayout(UUID.randomUUID(), 100, "IBAN-1", "REQUESTED", null, "now()"));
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

    private void insertPayout(UUID walletId, long amount, String destination, String status, String failureReason,
            String nextActionAtExpression) {
        jdbc.sql("""
                insert into payout (id, wallet_id, amount, currency, destination, status, attempts,
                                    next_action_at, failure_reason, created_at, updated_at)
                values (?, ?, ?, 'SAR', ?, ?, 0, %s, ?, now(), now())""".formatted(nextActionAtExpression))
                .params(UUID.randomUUID(), walletId, amount, destination, status, failureReason).update();
    }
}
