package com.ledger.outbox;

import org.apache.kafka.clients.admin.NewTopic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Chooses where outbox events go, with {@code ledger.outbox.publisher}:
 * <ul>
 *   <li>{@code log} (default): logs each event. Tests and local runs need no broker.</li>
 *   <li>{@code kafka}: publishes to the {@code ledger.outbox.topic} topic, which the workflow
 *       engine consumes.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OutboxProperties.class)
class OutboxPublisherConfig {

    @Bean
    @ConditionalOnProperty(name = "ledger.outbox.publisher", havingValue = "log", matchIfMissing = true)
    OutboxPublisher loggingOutboxPublisher() {
        Logger log = LoggerFactory.getLogger("outbox");
        return event -> log.info("event id={} type={} aggregate={}:{} payload={}", event.eventId(),
                event.eventType(), event.aggregateType(), event.aggregateId(), event.payload());
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "ledger.outbox.publisher", havingValue = "kafka")
    static class Kafka {

        @Bean
        OutboxPublisher kafkaOutboxPublisher(KafkaTemplate<String, String> kafka, JsonMapper json,
                OutboxProperties props) {
            return new KafkaOutboxPublisher(kafka, json, props.topic(), props.sendTimeout());
        }

        /**
         * The ledger owns its topic. Partitions are keyed by aggregate ID, so each transaction's
         * or settlement's events stay in order; more partitions only add consumer parallelism.
         */
        @Bean
        NewTopic ledgerEventsTopic(OutboxProperties props) {
            return TopicBuilder.name(props.topic()).partitions(props.partitions()).build();
        }
    }
}
