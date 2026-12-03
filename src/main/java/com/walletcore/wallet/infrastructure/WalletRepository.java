package com.walletcore.wallet.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Currency;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.walletcore.wallet.domain.Wallet;

@Repository
public class WalletRepository {

    private final JdbcClient jdbc;

    public WalletRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Wallet insert(UUID id, String ownerRef, Currency currency, UUID availableAccountId, UUID heldAccountId) {
        return jdbc.sql("""
                insert into wallet (id, owner_ref, currency, available_account_id, held_account_id)
                values (?, ?, ?, ?, ?)
                returning id, owner_ref, currency, available_account_id, held_account_id, created_at""")
                .params(id, ownerRef, currency.getCurrencyCode(), availableAccountId, heldAccountId)
                .query(WalletRepository::mapWallet)
                .single();
    }

    public Optional<Wallet> find(UUID id) {
        return jdbc.sql("""
                select id, owner_ref, currency, available_account_id, held_account_id, created_at
                from wallet where id = ?""")
                .param(id)
                .query(WalletRepository::mapWallet)
                .optional();
    }

    private static Wallet mapWallet(ResultSet rs, int row) throws SQLException {
        return new Wallet(
                rs.getObject("id", UUID.class),
                rs.getString("owner_ref"),
                Currency.getInstance(rs.getString("currency")),
                rs.getObject("available_account_id", UUID.class),
                rs.getObject("held_account_id", UUID.class),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
