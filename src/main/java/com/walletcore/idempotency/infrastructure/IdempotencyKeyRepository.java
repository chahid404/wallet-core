package com.walletcore.idempotency.infrastructure;

import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.walletcore.idempotency.domain.RecordedRequest;
import com.walletcore.idempotency.domain.RequestInProgressException;
import com.walletcore.idempotency.domain.StoredResponse;

@Repository
public class IdempotencyKeyRepository {

    private static final String KEY_WAIT_LIMIT = "5s";
    private static final String NO_WAIT_LIMIT = "0";
    private static final String LOCK_NOT_AVAILABLE = "55P03";

    private final JdbcClient jdbc;

    public IdempotencyKeyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean insertIfAbsent(String key, byte[] requestHash) {
        setLockTimeout(KEY_WAIT_LIMIT);
        try {
            boolean inserted = jdbc.sql("""
                    insert into idempotency_key (key, request_hash) values (?, ?)
                    on conflict (key) do nothing""")
                    .params(key, requestHash)
                    .update() == 1;
            setLockTimeout(NO_WAIT_LIMIT);
            return inserted;
        } catch (UncategorizedSQLException exception) {
            if (LOCK_NOT_AVAILABLE.equals(exception.getSQLException().getSQLState())) {
                throw new RequestInProgressException();
            }
            throw exception;
        }
    }

    private void setLockTimeout(String value) {
        jdbc.sql("select set_config('lock_timeout', ?, true)").param(value).query(String.class).single();
    }

    public RecordedRequest find(String key) {
        return jdbc.sql("""
                select request_hash, response_status, response_body from idempotency_key
                where key = ? and response_status is not null""")
                .param(key)
                .query((rs, row) -> new RecordedRequest(
                        rs.getBytes("request_hash"),
                        new StoredResponse(rs.getInt("response_status"), rs.getString("response_body"))))
                .single();
    }

    public void storeResponse(String key, StoredResponse response) {
        jdbc.sql("update idempotency_key set response_status = ?, response_body = ? where key = ?")
                .params(response.status(), response.body(), key)
                .update();
    }
}
