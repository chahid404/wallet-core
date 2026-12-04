package com.walletcore.reporting.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.walletcore.reporting.domain.PostedTransaction.Entry;

class PostedTransactionTest {

    private static final Instant NOW = Instant.parse("2026-12-04T10:00:00Z");

    @Test
    void creditedSumIgnoresNegativeEntries() {
        PostedTransaction transaction = new PostedTransaction("TRANSFER", NOW,
                List.of(new Entry(-700, "SAR"), new Entry(300, "SAR"), new Entry(400, "SAR")));

        assertThat(transaction.creditedByCurrency()).isEqualTo(Map.of("SAR", 700L));
    }

    @Test
    void twoCurrenciesGiveTwoSums() {
        PostedTransaction transaction = new PostedTransaction("TRANSFER", NOW,
                List.of(new Entry(-700, "SAR"), new Entry(700, "SAR"), new Entry(-5, "USD"), new Entry(5, "USD")));

        assertThat(transaction.creditedByCurrency()).isEqualTo(Map.of("SAR", 700L, "USD", 5L));
    }

    @Test
    void aNullEntryIsMalformed() {
        assertThatThrownBy(() -> new PostedTransaction("TRANSFER", NOW, Arrays.asList(new Entry(5, "SAR"), null)))
                .isInstanceOf(MalformedEventException.class);
    }

    @Test
    void creditsPastTheLongRangeOverflowInsteadOfWrapping() {
        PostedTransaction transaction = new PostedTransaction("TRANSFER", NOW,
                List.of(new Entry(Long.MAX_VALUE, "SAR"), new Entry(1, "SAR")));

        assertThatThrownBy(transaction::creditedByCurrency).isInstanceOf(ArithmeticException.class);
    }

    @Test
    void onlyTheTransferTypeIsATransfer() {
        assertThat(new PostedTransaction("TRANSFER", NOW, List.of()).isTransfer()).isTrue();
        assertThat(new PostedTransaction("TOP_UP", NOW, List.of()).isTransfer()).isFalse();
        assertThat(new PostedTransaction("PAYOUT_HOLD", NOW, List.of()).isTransfer()).isFalse();
    }
}
