package com.connectone.notification;

import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Gives every integration test a real, throw-away PostgreSQL 17 started by Testcontainers (Docker must be running).
 *
 * <p>The container is started once per test JVM and shared by every Spring test context, so the slow part (pulling and
 * booting PostgreSQL) happens only once. Each context wipes and re-migrates the schema with Flyway, which is safe because
 * this database exists only for the test run.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestDatabaseConfiguration {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17")
            .withDatabaseName("connectone_notifications_test")
            .withUsername("connectone_app")
            .withPassword("test-only-password");

    static {
        POSTGRES.start(); // stopped automatically by Testcontainers when the JVM exits
    }

    /** Points spring.datasource.* at the container (overrides the localhost:5434 values from application.yml). */
    @Bean
    DynamicPropertyRegistrar postgresProperties() {
        return registry -> {
            registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
            registry.add("spring.datasource.username", POSTGRES::getUsername);
            registry.add("spring.datasource.password", POSTGRES::getPassword);
        };
    }

    @Bean
    FlywayMigrationStrategy cleanThenMigrate() {
        return flyway -> {
            flyway.clean();
            flyway.migrate();
        };
    }
}
