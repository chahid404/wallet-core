package com.walletcore.payout.application;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

class PayoutJobsTest {

    @Test
    void theWorkerJobProcessesPayoutsUntilNoneIsDue() {
        PayoutProcessor processor = mock(PayoutProcessor.class);
        when(processor.processOneDuePayout()).thenReturn(true, true, false);

        new PayoutJobs(processor).processDuePayouts();

        verify(processor, times(3)).processOneDuePayout();
    }

    @Test
    void theReconciliationJobChecksPayoutsUntilNoneIsDue() {
        PayoutProcessor processor = mock(PayoutProcessor.class);
        when(processor.reconcileOneStuckPayout()).thenReturn(true, true, false);

        new PayoutJobs(processor).reconcileStuckPayouts();

        verify(processor, times(3)).reconcileOneStuckPayout();
    }
}
