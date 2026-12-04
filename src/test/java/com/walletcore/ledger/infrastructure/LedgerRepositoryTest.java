package com.walletcore.ledger.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.walletcore.TestPostgres;

@SpringBootTest
@Import(TestPostgres.Config.class)
class LedgerRepositoryTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final long WAIT_SECONDS = 10;

    @Autowired
    LedgerRepository repository;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate tx;

    @Test
    void balancesAreLockedInAccountIdOrderWhateverOrderTheCallerGives() {
        UUID first = newAccount();
        UUID second = newAccount();

        List<UUID> lockedInGivenOrder = lockedOrder(List.of(first, second));
        List<UUID> lockedInReverseOrder = lockedOrder(List.of(second, first));

        List<UUID> databaseOrder = databaseOrder(first, second);
        assertThat(lockedInGivenOrder).containsExactlyElementsOf(databaseOrder);
        assertThat(lockedInReverseOrder).containsExactlyElementsOf(databaseOrder);
    }

    @Test
    void theLowerAccountIdIsLockedBeforeTheHigherOneWhateverOrderTheCallerGives() throws Exception {
        List<UUID> databaseOrder = databaseOrder(newAccount(), newAccount());
        UUID lower = databaseOrder.get(0);
        UUID higher = databaseOrder.get(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (Connection holder = TestPostgres.dataSource().getConnection()) {
            holder.setAutoCommit(false);
            int holderPid = lockBalanceRow(holder, higher);
            Future<List<UUID>> call = worker.submit(() -> lockedOrder(List.of(higher, lower)));

            await().atMost(WAIT_SECONDS, TimeUnit.SECONDS).until(() -> backendsBlockedBy(holderPid) == 1);

            assertThat(balanceRowIsFree(lower)).as("lower account id is already locked").isFalse();
            holder.rollback();
            assertThat(call.get(WAIT_SECONDS, TimeUnit.SECONDS)).containsExactly(lower, higher);
        } finally {
            worker.shutdownNow();
        }
    }

    private UUID newAccount() {
        UUID accountId = UUID.randomUUID();
        repository.insertAccountWithZeroBalance(accountId, SAR);
        return accountId;
    }

    private List<UUID> databaseOrder(UUID first, UUID second) {
        return jdbc.sql("select id from account where id = any(?) order by id")
                .param(new UUID[] {first, second}).query(UUID.class).list();
    }

    private List<UUID> lockedOrder(List<UUID> accountIds) {
        return tx.execute(status -> List.copyOf(repository.lockBalancesInAccountIdOrder(accountIds).keySet()));
    }

    private static int lockBalanceRow(Connection connection, UUID accountId) throws Exception {
        try (PreparedStatement lock = connection.prepareStatement(
                "select account_id from account_balance where account_id = ? for update")) {
            lock.setObject(1, accountId);
            lock.executeQuery().close();
        }
        try (PreparedStatement pid = connection.prepareStatement("select pg_backend_pid()");
                ResultSet result = pid.executeQuery()) {
            result.next();
            return result.getInt(1);
        }
    }

    private int backendsBlockedBy(int holderPid) {
        return jdbc.sql("select count(*) from pg_stat_activity where ? = any(pg_blocking_pids(pid))")
                .param(holderPid).query(Integer.class).single();
    }

    private boolean balanceRowIsFree(UUID accountId) {
        return jdbc.sql("""
                select count(*) from (
                  select 1 from account_balance where account_id = ? for update skip locked
                ) free""").param(accountId).query(Integer.class).single() == 1;
    }
}
