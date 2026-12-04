package com.walletcore.ledger.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Currency;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.walletcore.TestPostgres;
import com.walletcore.ledger.domain.InsufficientFundsException;
import com.walletcore.ledger.domain.Money;
import com.walletcore.ledger.domain.Posting;

@SpringBootTest
@Import(TestPostgres.Config.class)
class LedgerEventsTest {

    private static final Currency SAR = Currency.getInstance("SAR");

    @Autowired
    Ledger ledger;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ObjectMapper objectMapper;

    @Test
    void everyPostWritesOneEventWithTheTransactionAndItsEntries() throws Exception {
        UUID source = open();
        UUID target = open();
        UUID funding = tx.execute(s -> ledger.systemAccount("FUNDING", SAR));
        tx.executeWithoutResult(s -> ledger.post("TEST",
                List.of(posting(funding, -500), posting(source, 500))));

        UUID transactionId = tx.execute(s -> {
            UUID id = ledger.post("TRANSFER", List.of(posting(source, -200), posting(target, 200)));
            assertThat(payloadsOf(id)).hasSize(1);
            return id;
        });

        List<String> payloads = payloadsOf(transactionId);
        assertThat(payloads).hasSize(1);
        JsonNode payload = objectMapper.readTree(payloads.get(0));
        assertThat(payload.get("transactionId").asText()).isEqualTo(transactionId.toString());
        assertThat(payload.get("type").asText()).isEqualTo("TRANSFER");
        assertThat(Instant.parse(payload.get("createdAt").asText())).isEqualTo(createdAtOf(transactionId));
        assertThat(payload.get("entries")).hasSize(2);
        assertThat(entryOf(payload, source).get("amount").isIntegralNumber()).isTrue();
        assertThat(entryOf(payload, source).get("amount").asLong()).isEqualTo(-200);
        assertThat(entryOf(payload, source).get("currency").asText()).isEqualTo("SAR");
        assertThat(entryOf(payload, target).get("amount").isIntegralNumber()).isTrue();
        assertThat(entryOf(payload, target).get("amount").asLong()).isEqualTo(200);
        assertThat(entryOf(payload, target).get("currency").asText()).isEqualTo("SAR");
    }

    @Test
    void aRejectedPostWritesNoEvent() {
        UUID source = open();
        UUID target = open();

        assertThatThrownBy(() -> tx.executeWithoutResult(s -> ledger.post("TRANSFER",
                List.of(posting(source, -1), posting(target, 1)))))
                .isInstanceOf(InsufficientFundsException.class);

        Long events = jdbc.sql("""
                select count(*) from outbox_event
                where topic = ? and payload::text like '%' || ? || '%'""")
                .params("ledger.transaction.posted", source.toString())
                .query(Long.class).single();
        assertThat(events).isZero();
    }

    private List<String> payloadsOf(UUID transactionId) {
        return jdbc.sql("""
                select payload::text from outbox_event
                where aggregate_id = ? and topic = 'ledger.transaction.posted'""")
                .param(transactionId.toString())
                .query(String.class).list();
    }

    private static JsonNode entryOf(JsonNode payload, UUID accountId) {
        for (JsonNode entry : payload.get("entries")) {
            if (entry.get("accountId").asText().equals(accountId.toString())) {
                return entry;
            }
        }
        throw new AssertionError("No entry for account " + accountId);
    }

    private Instant createdAtOf(UUID transactionId) {
        return jdbc.sql("select created_at from ledger_transaction where id = ?")
                .param(transactionId).query(OffsetDateTime.class).single().toInstant();
    }

    private UUID open() {
        return tx.execute(s -> ledger.openAccount(SAR));
    }

    private static Posting posting(UUID account, long amount) {
        return new Posting(account, new Money(amount, SAR));
    }
}
