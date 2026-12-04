package com.ledger.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Default publisher until a broker exists (Kafka/RabbitMQ arrive with the workflow-engine
 * project): logs each event. Replace by defining another {@link OutboxPublisher} bean.
 */
@Configuration
class OutboxPublisherConfig {

    @Bean
    @ConditionalOnMissingBean(OutboxPublisher.class)
    OutboxPublisher loggingOutboxPublisher() {
        Logger log = LoggerFactory.getLogger("outbox");
        return event -> log.info("event id={} type={} aggregate={}:{} payload={}", event.eventId(),
                event.eventType(), event.aggregateType(), event.aggregateId(), event.payload());
    }
}
