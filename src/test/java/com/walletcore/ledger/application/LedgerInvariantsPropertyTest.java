package com.walletcore.ledger.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.walletcore.TestPostgres;
import com.walletcore.ledger.domain.InsufficientFundsException;
import com.walletcore.ledger.domain.Money;
import com.walletcore.ledger.domain.Posting;
import com.walletcore.ledger.infrastructure.LedgerRepository;
import com.walletcore.outbox.application.Outbox;
import com.walletcore.outbox.infrastructure.OutboxRepository;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

class LedgerInvariantsPropertyTest {

    private static final Currency SAR = Currency.getInstance("SAR");
    private static final int ACCOUNTS = 4;

    private static final DataSource DATA_SOURCE = TestPostgres.dataSource();

    private final JdbcClient jdbc = JdbcClient.create(DATA_SOURCE);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE));
    private final Ledger ledger = new Ledger(new LedgerRepository(jdbc),
            new Outbox(new OutboxRepository(jdbc), JsonMapper.builder().findAndAddModules()
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build()));

    private sealed interface Operation {
    }

    private record Fund(int account, long amount) implements Operation {
    }

    private record Move(int from, int to, long amount) implements Operation {
    }

    @Property(tries = 200)
    void randomPostingSequencesKeepTheLedgerConsistent(@ForAll("operations") List<Operation> operations) {
        List<UUID> accounts = new ArrayList<>();
        UUID funding = tx.execute(s -> {
            for (int i = 0; i < ACCOUNTS; i++) {
                accounts.add(ledger.openAccount(SAR));
            }
            return ledger.systemAccount("FUNDING", SAR);
        });
        long totalFunded = 0;
        for (Operation operation : operations) {
            switch (operation) {
                case Fund(var account, var amount) -> {
                    post(funding, accounts.get(account), amount);
                    totalFunded += amount;
                }
                case Move(var from, var to, var amount) -> {
                    try {
                        post(accounts.get(from), accounts.get(to), amount);
                    } catch (InsufficientFundsException expected) {
                    }
                }
            }
        }

        BigDecimal globalSum = jdbc.sql("select coalesce(sum(amount), 0) from ledger_entry")
                .query(BigDecimal.class).single();
        assertThat(globalSum).isEqualByComparingTo(BigDecimal.ZERO);

        long sumOfBalances = 0;
        for (UUID account : accounts) {
            long stored = tx.execute(s -> ledger.balances(List.of(account)).get(account)).minorUnits();
            long sumOfEntries = jdbc.sql("select coalesce(sum(amount), 0) from ledger_entry where account_id = ?")
                    .param(account).query(Long.class).single();
            assertThat(stored).isEqualTo(sumOfEntries).isNotNegative();
            sumOfBalances += stored;
        }
        assertThat(sumOfBalances).isEqualTo(totalFunded);
    }

    @Provide
    Arbitrary<List<Operation>> operations() {
        Arbitrary<Integer> account = Arbitraries.integers().between(0, ACCOUNTS - 1);
        Arbitrary<Long> amount = Arbitraries.longs().between(1, 10_000);
        Arbitrary<Operation> fund = Combinators.combine(account, amount).as(Fund::new);
        Arbitrary<Operation> move = Combinators.combine(account, account, amount)
                .filter((from, to, n) -> !from.equals(to)).as(Move::new);
        return Arbitraries.oneOf(fund, move).list().ofMinSize(1).ofMaxSize(40);
    }

    private void post(UUID from, UUID to, long amount) {
        tx.executeWithoutResult(s -> ledger.post("PROPERTY", List.of(
                new Posting(from, new Money(-amount, SAR)), new Posting(to, new Money(amount, SAR)))));
    }
}
