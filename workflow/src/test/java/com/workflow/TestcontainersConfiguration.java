package com.workflow;

import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    /** The role the migrations create; the application connects as it, as in production. */
    public static final String APP_USER = "workflow_app";

    @Bean
    PostgreSQLContainer postgresContainer() {
        return new PostgreSQLContainer("postgres:16-alpine");
    }

    /**
     * Not {@code @ServiceConnection}: that would connect the application as the container's
     * superuser, and superusers bypass row-level security. Flyway still migrates as the
     * superuser ({@code spring.flyway.user} in the test properties).
     */
    @Bean
    JdbcConnectionDetails appConnection(PostgreSQLContainer postgres) {
        return new JdbcConnectionDetails() {
            @Override
            public String getUsername() {
                return APP_USER;
            }

            @Override
            public String getPassword() {
                return APP_USER;
            }

            @Override
            public String getJdbcUrl() {
                return postgres.getJdbcUrl();
            }
        };
    }

    @Bean
    @org.springframework.context.annotation.Primary
    MutableClock testClock() {
        return new MutableClock();
    }

    @Bean
    @ServiceConnection
    KafkaContainer kafkaContainer() {
        return new KafkaContainer("apache/kafka-native:4.4.0");
    }
}
