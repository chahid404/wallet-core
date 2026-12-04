package com.walletcore.wallet.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Currency;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.walletcore.ledger.domain.Money;
import com.walletcore.wallet.domain.Hold;
import com.walletcore.wallet.domain.HoldStatus;

@Repository
public class HoldRepository {

    private static final String SELECT_HOLD = """
            select h.id, h.wallet_id, h.amount, h.captured_amount, h.status,
                   h.expires_at, h.created_at, h.updated_at, w.currency
            from hold h join wallet w on w.id = h.wallet_id
            """;

    private final JdbcClient jdbc;

    public HoldRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(Hold hold) {
        jdbc.sql("""
                insert into hold (id, wallet_id, amount, captured_amount, status, expires_at, created_at, updated_at)
                values (?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(hold.id(), hold.walletId(), hold.amount().minorUnits(), hold.capturedAmount().minorUnits(),
                        hold.status().name(), utc(hold.expiresAt()), utc(hold.createdAt()), utc(hold.updatedAt()))
                .update();
    }

    public Optional<Hold> find(UUID id) {
        return jdbc.sql(SELECT_HOLD + "where h.id = ?").param(id).query(HoldRepository::mapHold).optional();
    }

    public Optional<Hold> findForUpdate(UUID id) {
        return jdbc.sql(SELECT_HOLD + "where h.id = ? for update of h").param(id).query(HoldRepository::mapHold).optional();
    }

    public Optional<Hold> findOneDueForUpdateSkippingLocked(Instant now) {
        return jdbc.sql(SELECT_HOLD + """
                where h.status = 'AUTHORIZED' and h.expires_at <= ?
                order by h.expires_at
                for update of h skip locked
                limit 1""")
                .param(utc(now)).query(HoldRepository::mapHold).optional();
    }

    public void update(Hold hold) {
        jdbc.sql("update hold set status = ?, captured_amount = ?, updated_at = ? where id = ?")
                .params(hold.status().name(), hold.capturedAmount().minorUnits(), utc(hold.updatedAt()), hold.id())
                .update();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static Hold mapHold(ResultSet rs, int row) throws SQLException {
        Currency currency = Currency.getInstance(rs.getString("currency"));
        return new Hold(
                rs.getObject("id", UUID.class),
                rs.getObject("wallet_id", UUID.class),
                new Money(rs.getLong("amount"), currency),
                new Money(rs.getLong("captured_amount"), currency),
                HoldStatus.valueOf(rs.getString("status")),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
}
