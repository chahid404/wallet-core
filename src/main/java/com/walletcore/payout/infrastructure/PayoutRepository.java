package com.walletcore.payout.infrastructure;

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
import com.walletcore.payout.domain.Payout;
import com.walletcore.payout.domain.PayoutFailureReason;
import com.walletcore.payout.domain.PayoutStatus;

@Repository
public class PayoutRepository {

    private static final String SELECT_PAYOUT = """
            select id, wallet_id, amount, currency, destination, status, attempts,
                   next_action_at, failure_reason, created_at, updated_at
            from payout
            """;

    private static final String UPDATE_PAYOUT = """
            update payout set status = ?, attempts = ?, next_action_at = ?, failure_reason = ?, updated_at = ?
            where id = ?""";

    private final JdbcClient jdbc;

    public PayoutRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(Payout payout) {
        jdbc.sql("""
                insert into payout (id, wallet_id, amount, currency, destination, status, attempts,
                                    next_action_at, failure_reason, created_at, updated_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(payout.id(), payout.walletId(), payout.amount().minorUnits(),
                        payout.amount().currency().getCurrencyCode(), payout.destination(), payout.status().name(),
                        payout.attempts(), utc(payout.nextActionAt()), reasonName(payout),
                        utc(payout.createdAt()), utc(payout.updatedAt()))
                .update();
    }

    public Optional<Payout> find(UUID id) {
        return jdbc.sql(SELECT_PAYOUT + "where id = ?").param(id).query(PayoutRepository::mapPayout).optional();
    }

    public Optional<Payout> findForUpdate(UUID id) {
        return jdbc.sql(SELECT_PAYOUT + "where id = ? for update").param(id)
                .query(PayoutRepository::mapPayout).optional();
    }

    public Optional<Payout> findOneDueForUpdateSkippingLocked(PayoutStatus status, Instant now) {
        return jdbc.sql(SELECT_PAYOUT + """
                where status = ? and next_action_at <= ?
                order by next_action_at
                for update skip locked
                limit 1""")
                .params(status.name(), utc(now)).query(PayoutRepository::mapPayout).optional();
    }

    public void update(Payout payout) {
        jdbc.sql(UPDATE_PAYOUT)
                .params(payout.status().name(), payout.attempts(), utc(payout.nextActionAt()), reasonName(payout),
                        utc(payout.updatedAt()), payout.id())
                .update();
    }

    public boolean updateIfStillClaimed(Payout next, int claimedAttempts) {
        return jdbc.sql(UPDATE_PAYOUT + " and status = 'PROCESSING' and attempts = ?")
                .params(next.status().name(), next.attempts(), utc(next.nextActionAt()), reasonName(next),
                        utc(next.updatedAt()), next.id(), claimedAttempts)
                .update() == 1;
    }

    private static String reasonName(Payout payout) {
        return payout.failureReason() == null ? null : payout.failureReason().name();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Payout mapPayout(ResultSet rs, int row) throws SQLException {
        String reason = rs.getString("failure_reason");
        OffsetDateTime nextActionAt = rs.getObject("next_action_at", OffsetDateTime.class);
        return new Payout(
                rs.getObject("id", UUID.class),
                rs.getObject("wallet_id", UUID.class),
                new Money(rs.getLong("amount"), Currency.getInstance(rs.getString("currency"))),
                rs.getString("destination"),
                PayoutStatus.valueOf(rs.getString("status")),
                rs.getInt("attempts"),
                nextActionAt == null ? null : nextActionAt.toInstant(),
                reason == null ? null : PayoutFailureReason.valueOf(reason),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
}
