package com.walletcore;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class WalletCoreApplicationClockTest {

    private static final int SAMPLES = 20;

    @Test
    void theProductionClockOnlyShowsWholeMicroseconds() {
        Clock clock = new WalletCoreApplication().clockTickingInTheMicrosecondsPostgresStores();
        List<Instant> instants = new ArrayList<>();
        for (int i = 0; i < SAMPLES; i++) {
            instants.add(clock.instant());
        }

        assertThat(instants).allSatisfy(instant -> assertThat(instant.getNano() % 1_000).isZero());
    }
}
