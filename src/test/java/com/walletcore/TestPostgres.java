package com.walletcore;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.testcontainers.containers.PostgreSQLContainer;

public final class TestPostgres {

    public static final PostgreSQLContainer<?> CONTAINER = new PostgreSQLContainer<>("postgres:17-alpine");

    private static final TestClock CLOCK = new TestClock();

    private static final DataSource DATA_SOURCE;

    static {
        CONTAINER.start();
        DATA_SOURCE = DataSourceBuilder.create()
                .url(CONTAINER.getJdbcUrl()).username(CONTAINER.getUsername()).password(CONTAINER.getPassword())
                .build();
        Flyway.configure().dataSource(DATA_SOURCE).load().migrate();
    }

    private TestPostgres() {
    }

    public static DataSource dataSource() {
        return DATA_SOURCE;
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Config {

        @Bean(destroyMethod = "")
        @ServiceConnection
        PostgreSQLContainer<?> postgres() {
            return CONTAINER;
        }

        @Bean
        @Primary
        TestClock testClock() {
            return CLOCK;
        }
    }
}
