package com.walletcore.idempotency.infrastructure;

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
class IdempotencySchemaTest {

    private static final String CHECK_VIOLATION = "23514";
    private static final String UNIQUE_VIOLATION = "23505";

    @Autowired
    JdbcClient jdbc;

    @Test
    void rejectsAnEmptyKey() {
        assertThatThrownBy(() -> insert("", new byte[32]))
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo(CHECK_VIOLATION));
    }

    @Test
    void rejectsAKeyLongerThan255() {
        assertThatThrownBy(() -> insert("k".repeat(256), new byte[32]))
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo(CHECK_VIOLATION));
    }

    @Test
    void rejectsAHashThatIsNot32Bytes() {
        assertThatThrownBy(() -> insert(UUID.randomUUID().toString(), new byte[31]))
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo(CHECK_VIOLATION));
    }

    @Test
    void rejectsAStatusWithoutABody() {
        assertThatThrownBy(() -> jdbc.sql("""
                insert into idempotency_key (key, request_hash, response_status) values (?, ?, 201)""")
                .params(UUID.randomUUID().toString(), new byte[32]).update())
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo(CHECK_VIOLATION));
    }

    @Test
    void rejectsASecondRowWithTheSameKey() {
        String key = UUID.randomUUID().toString();
        insert(key, new byte[32]);

        assertThatThrownBy(() -> insert(key, new byte[32]))
                .rootCause().isInstanceOfSatisfying(SQLException.class,
                        e -> assertThat(e.getSQLState()).isEqualTo(UNIQUE_VIOLATION));
    }

    private void insert(String key, byte[] hash) {
        jdbc.sql("insert into idempotency_key (key, request_hash) values (?, ?)").params(key, hash).update();
    }
}
