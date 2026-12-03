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

import com.walletcore.TestPostgres;

@SpringBootTest
@Import(TestPostgres.Config.class)
class WalletSchemaTest {

    private static final String CHECK_VIOLATION = "23514";
    private static final String FOREIGN_KEY_VIOLATION = "23503";

    @Autowired
    JdbcClient jdbc;

    @Test
    void rejectsWalletWhoseAvailableAndHeldAccountAreTheSame() {
        UUID account = newAccount("SAR");

        assertThatThrownBy(() -> newWallet("SAR", account, account))
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo(CHECK_VIOLATION));
    }

    @Test
    void rejectsWalletPointingAtAnAccountOfAnotherCurrency() {
        UUID available = newAccount("USD");
        UUID held = newAccount("USD");

        assertThatThrownBy(() -> newWallet("SAR", available, held))
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo(FOREIGN_KEY_VIOLATION));
    }

    private UUID newAccount(String currency) {
        UUID id = UUID.randomUUID();
        jdbc.sql("insert into account (id, currency) values (?, ?)").params(id, currency).update();
        return id;
    }

    private void newWallet(String currency, UUID availableAccountId, UUID heldAccountId) {
        jdbc.sql("""
                insert into wallet (id, owner_ref, currency, available_account_id, held_account_id)
                values (?, 'owner', ?, ?, ?)""")
                .params(UUID.randomUUID(), currency, availableAccountId, heldAccountId).update();
    }
}
