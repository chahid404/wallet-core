package com.walletcore.ledger.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.walletcore.TestPostgres;

@SpringBootTest
@Import(TestPostgres.Config.class)
class LedgerSchemaTest {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate tx;

    @Test
    void rejectsTransactionThatDoesNotSumToZero() {
        UUID a = newAccount("SAR");
        UUID b = newAccount("SAR");

        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            UUID txId = newTransaction();
            newEntry(txId, a, "SAR", 100);
            newEntry(txId, b, "SAR", -90);
        })).rootCause().hasMessageContaining("does not sum to zero");
    }

    @Test
    void rejectsTransactionWithMixedCurrencies() {
        UUID sar = newAccount("SAR");
        UUID usd = newAccount("USD");

        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            UUID txId = newTransaction();
            newEntry(txId, sar, "SAR", -100);
            newEntry(txId, usd, "USD", 100);
        })).rootCause().hasMessageContaining("does not sum to zero in one currency");
    }

    @Test
    void rejectsTransactionWithoutEntries() {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> newTransaction()))
                .rootCause().hasMessageContaining("does not sum to zero");
    }

    @Test
    void acceptsBalancedTransaction() {
        UUID a = newAccount("SAR");
        UUID b = newAccount("SAR");

        UUID txId = postBalanced(a, b);

        assertThat(jdbc.sql("select count(*) from ledger_transaction where id = ?").param(txId)
                .query(Integer.class).single()).isEqualTo(1);
        List<Long> amounts = jdbc.sql("select amount from ledger_entry where transaction_id = ? order by amount")
                .param(txId).query(Long.class).list();
        assertThat(amounts).containsExactly(-100L, 100L);
    }

    @Test
    void rejectsEntryInAnotherCurrencyThanItsAccount() {
        UUID sar = newAccount("SAR");
        UUID usd = newAccount("USD");

        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            UUID txId = newTransaction();
            newEntry(txId, sar, "USD", 100);
            newEntry(txId, usd, "USD", -100);
        })).isInstanceOf(DataIntegrityViolationException.class)
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo("23503"));
    }

    @Test
    void balanceCheckCannotBeFooledByATempTable() {
        UUID a = newAccount("SAR");
        UUID b = newAccount("SAR");

        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            UUID txId = newTransaction();
            jdbc.sql("create temp table ledger_entry (like public.ledger_entry including defaults) on commit drop").update();
            jdbc.sql("insert into pg_temp.ledger_entry (transaction_id, account_id, currency, amount) values (?, ?, 'SAR', -100), (?, ?, 'SAR', 100)")
                    .params(txId, a, txId, b).update();
            jdbc.sql("insert into public.ledger_entry (transaction_id, account_id, currency, amount) values (?, ?, 'SAR', 100)")
                    .params(txId, a).update();
        })).rootCause().hasMessageContaining("does not sum to zero");
    }

    @Test
    void rejectsUpdateOfEntry() {
        UUID txId = postBalanced(newAccount("SAR"), newAccount("SAR"));

        assertThatThrownBy(() -> jdbc.sql("update ledger_entry set amount = 5 where transaction_id = ?")
                .param(txId).update())
                .rootCause().hasMessageContaining("append-only");
    }

    @Test
    void rejectsDeleteOfEntry() {
        UUID txId = postBalanced(newAccount("SAR"), newAccount("SAR"));

        assertThatThrownBy(() -> jdbc.sql("delete from ledger_entry where transaction_id = ?")
                .param(txId).update())
                .rootCause().hasMessageContaining("append-only");
    }

    @Test
    void rejectsTruncateOfEntries() {
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            s.setRollbackOnly();
            jdbc.sql("truncate ledger_entry").update();
        })).rootCause().hasMessageContaining("append-only");
    }

    @Test
    void rejectsUpdateOfTransaction() {
        UUID txId = postBalanced(newAccount("SAR"), newAccount("SAR"));

        assertThatThrownBy(() -> jdbc.sql("update ledger_transaction set type = 'x' where id = ?")
                .param(txId).update())
                .rootCause().hasMessageContaining("append-only");
    }

    @Test
    void rejectsDeleteOfTransaction() {
        UUID txId = postBalanced(newAccount("SAR"), newAccount("SAR"));

        assertThatThrownBy(() -> jdbc.sql("delete from ledger_transaction where id = ?")
                .param(txId).update())
                .rootCause().hasMessageContaining("append-only");
    }

    @Test
    void rejectsNegativeStoredBalance() {
        UUID account = newAccount("SAR");
        jdbc.sql("insert into account_balance (account_id, balance) values (?, 0)").param(account).update();

        assertThatThrownBy(() -> jdbc.sql("update account_balance set balance = -1 where account_id = ?")
                .param(account).update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void seedsSystemAccountsForSar() {
        List<String> codes = jdbc.sql("select system_code from account where currency = 'SAR' and system_code is not null")
                .query(String.class).list();
        assertThat(codes).contains("FUNDING", "CARD_SETTLEMENT", "PAYOUT_CLEARING", "BANK");

        int withBalance = jdbc.sql("""
                select count(*) from account_balance b join account a on a.id = b.account_id
                where a.system_code is not null""").query(Integer.class).single();
        assertThat(withBalance).isZero();
    }

    @Test
    void rejectsEntriesAddedToACommittedTransaction() {
        UUID a = newAccount("SAR");
        UUID b = newAccount("SAR");
        UUID committed = postBalanced(a, b);

        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            newEntry(committed, a, "SAR", 50);
            newEntry(committed, b, "SAR", -50);
        })).rootCause().hasMessageContaining("is sealed");
    }

    private UUID postBalanced(UUID debited, UUID credited) {
        return tx.execute(s -> {
            UUID txId = newTransaction();
            newEntry(txId, debited, "SAR", -100);
            newEntry(txId, credited, "SAR", 100);
            return txId;
        });
    }

    private UUID newAccount(String currency) {
        UUID id = UUID.randomUUID();
        jdbc.sql("insert into account (id, currency) values (?, ?)").params(id, currency).update();
        return id;
    }

    private UUID newTransaction() {
        UUID id = UUID.randomUUID();
        jdbc.sql("insert into ledger_transaction (id, type) values (?, 'TEST')").param(id).update();
        return id;
    }

    private void newEntry(UUID txId, UUID account, String currency, long amount) {
        jdbc.sql("insert into ledger_entry (transaction_id, account_id, currency, amount) values (?, ?, ?, ?)")
                .params(txId, account, currency, amount).update();
    }
}
