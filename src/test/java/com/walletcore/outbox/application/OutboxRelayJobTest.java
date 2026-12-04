package com.walletcore.outbox.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

class OutboxRelayJobTest {

    private static final int FULL_BATCH = OutboxRelay.BATCH_SIZE;

    @Test
    void theJobPublishesBatchesUntilOneComesBackNotFull() {
        OutboxRelay relay = mock(OutboxRelay.class);
        when(relay.publishOneBatch()).thenReturn(FULL_BATCH, FULL_BATCH, FULL_BATCH - 1);

        new OutboxRelayJob(relay).publishUnpublishedEvents();

        verify(relay, times(3)).publishOneBatch();
    }

    @Test
    void theJobStopsAfterOneCallWhenThereIsNothingToPublish() {
        OutboxRelay relay = mock(OutboxRelay.class);
        when(relay.publishOneBatch()).thenReturn(0);

        new OutboxRelayJob(relay).publishUnpublishedEvents();

        verify(relay, times(1)).publishOneBatch();
    }

    @Test
    void anExceptionOfTheRelayLeavesTheJob() {
        OutboxRelay relay = mock(OutboxRelay.class);
        when(relay.publishOneBatch()).thenThrow(new IllegalStateException("send failed"));

        assertThatThrownBy(() -> new OutboxRelayJob(relay).publishUnpublishedEvents())
                .isInstanceOf(IllegalStateException.class);

        verify(relay, times(1)).publishOneBatch();
    }
}
