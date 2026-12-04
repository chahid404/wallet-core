package com.walletcore;

import java.time.Clock;
import java.time.Duration;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class WalletCoreApplication {

    @Bean
    Clock clockTickingInTheMicrosecondsPostgresStores() {
        return Clock.tick(Clock.systemUTC(), Duration.ofNanos(1_000));
    }

    public static void main(String[] args) {
        SpringApplication.run(WalletCoreApplication.class, args);
    }
}
