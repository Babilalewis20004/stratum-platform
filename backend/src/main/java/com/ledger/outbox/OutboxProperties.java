package com.ledger.outbox;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param topic       Kafka topic for ledger events
 * @param partitions  partitions when the ledger creates the topic
 * @param sendTimeout how long the relay waits for the broker to acknowledge one event
 */
@ConfigurationProperties("ledger.outbox")
public record OutboxProperties(
        @DefaultValue("ledger.events") String topic,
        @DefaultValue("6") int partitions,
        @DefaultValue("10s") Duration sendTimeout) {
}
