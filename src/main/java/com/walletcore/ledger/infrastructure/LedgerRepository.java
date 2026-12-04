package com.walletcore.ledger.infrastructure;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.Currency;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.walletcore.ledger.domain.LedgerEntry;
import com.walletcore.ledger.domain.Money;
import com.walletcore.ledger.domain.Posting;

@Repository
public class LedgerRepository {

    private final JdbcClient jdbc;

    public LedgerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insertAccountWithZeroBalance(UUID accountId, Currency currency) {
        jdbc.sql("insert into account (id, currency) values (?, ?)")
                .params(accountId, currency.getCurrencyCode()).update();
        jdbc.sql("insert into account_balance (account_id, balance) values (?, 0)")
                .param(accountId).update();
    }

    public Optional<UUID> findSystemAccount(String code, Currency currency) {
        return jdbc.sql("select id from account where system_code = ? and currency = ?")
                .params(code, currency.getCurrencyCode())
                .query(UUID.class)
                .optional();
    }

    public Map<UUID, Money> findBalances(Collection<UUID> accountIds) {
        Map<UUID, Money> balanceByAccount = new HashMap<>();
        jdbc.sql("""
                select b.account_id, b.balance, a.currency
                from account_balance b join account a on a.id = b.account_id
                where b.account_id = any(?)""")
                .param(accountIds.toArray(UUID[]::new))
                .query(rs -> {
                    balanceByAccount.put(rs.getObject("account_id", UUID.class),
                            new Money(rs.getLong("balance"), Currency.getInstance(rs.getString("currency"))));
                });
        return balanceByAccount;
    }

    public List<LedgerEntry> findEntriesBefore(UUID accountId, Long beforeEntryId, int limit) {
        long exclusiveUpperBound = beforeEntryId == null ? Long.MAX_VALUE : beforeEntryId;
        return jdbc.sql("""
                select e.id, e.transaction_id, t.type, e.amount, e.currency, t.created_at
                from ledger_entry e join ledger_transaction t on t.id = e.transaction_id
                where e.account_id = ? and e.id < ?
                order by e.id desc limit ?""")
                .params(accountId, exclusiveUpperBound, limit)
                .query((rs, row) -> new LedgerEntry(
                        rs.getLong("id"),
                        rs.getObject("transaction_id", UUID.class),
                        rs.getString("type"),
                        new Money(rs.getLong("amount"), Currency.getInstance(rs.getString("currency"))),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    public Map<UUID, Long> lockBalancesInAccountIdOrder(Collection<UUID> accountIds) {
        Map<UUID, Long> balanceByAccount = new LinkedHashMap<>();
        jdbc.sql("""
                select account_id, balance from account_balance
                where account_id = any(?) order by account_id for update""")
                .param(accountIds.toArray(UUID[]::new))
                .query(rs -> {
                    balanceByAccount.put(rs.getObject("account_id", UUID.class), rs.getLong("balance"));
                });
        return balanceByAccount;
    }

    public Instant insertTransaction(UUID transactionId, String type, List<Posting> postings) {
        Instant createdAt = jdbc.sql("insert into ledger_transaction (id, type) values (?, ?) returning created_at")
                .params(transactionId, type)
                .query(OffsetDateTime.class).single().toInstant();
        for (Posting posting : postings) {
            jdbc.sql("insert into ledger_entry (transaction_id, account_id, currency, amount) values (?, ?, ?, ?)")
                    .params(transactionId, posting.accountId(),
                            posting.amount().currency().getCurrencyCode(), posting.amount().minorUnits())
                    .update();
        }
        return createdAt;
    }

    public void updateBalance(UUID accountId, long balance) {
        jdbc.sql("update account_balance set balance = ? where account_id = ?")
                .params(balance, accountId).update();
    }
}
