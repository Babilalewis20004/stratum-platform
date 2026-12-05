package com.labelling.outbox;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Where outbox events go, chosen by {@code labelling.outbox.publisher}:
 * <ul>
 *   <li>{@code log} (default): logged. Tests and local runs need no broker.</li>
 *   <li>{@code kafka}: published to {@code labelling.outbox.topic}, which the workflow engine
 *       consumes, in the same envelope as the ledger's events.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class OutboxConfig {

    /** Publishes one event, or throws so the relay retries it later. */
    public interface Publisher extends Consumer<Outbox.Event> {}

    @Bean
    @ConditionalOnProperty(name = "labelling.outbox.publisher", havingValue = "log", matchIfMissing = true)
    Publisher loggingPublisher() {
        Logger log = LoggerFactory.getLogger("outbox");
        return e -> log.info("event id={} type={} {}:{} payload={}", e.eventId(), e.eventType(), e.aggregateType(),
                e.aggregateId(), e.payload());
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "labelling.outbox.publisher", havingValue = "kafka")
    static class Kafka {

        /**
         * The envelope the workflow engine already reads from the ledger:
         * {@code {eventId, eventType, aggregateType, aggregateId, occurredAt, payload}}, keyed by
         * aggregate (so events about one item stay in order), with the id and type as headers too.
         * Waits for the broker's acknowledgement ({@code acks=all}) before the relay marks it sent.
         */
        @Bean
        Publisher kafkaPublisher(KafkaTemplate<String, String> kafka, JsonMapper json,
                @Value("${labelling.outbox.topic}") String topic) {
            return e -> {
                ObjectNode envelope = json.createObjectNode();
                envelope.put("eventId", e.eventId().toString());
                envelope.put("eventType", e.eventType());
                envelope.put("aggregateType", e.aggregateType());
                envelope.put("aggregateId", e.aggregateId().toString());
                envelope.put("occurredAt", e.createdAt().toInstant().toString());
                envelope.set("payload", json.readTree(e.payload()));
                ProducerRecord<String, String> record =
                        new ProducerRecord<>(topic, e.aggregateId().toString(), json.writeValueAsString(envelope));
                record.headers().add("event-id", e.eventId().toString().getBytes(StandardCharsets.UTF_8));
                record.headers().add("event-type", e.eventType().getBytes(StandardCharsets.UTF_8));
                try {
                    kafka.send(record).get(10, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted publishing " + e.eventId(), ex);
                } catch (Exception ex) {
                    throw new IllegalStateException("Kafka did not acknowledge " + e.eventId() + ": " + ex.getMessage(), ex);
                }
            };
        }

        /** The labelling platform owns its topic, as the ledger owns its own. */
        @Bean
        NewTopic labellingEventsTopic(@Value("${labelling.outbox.topic}") String topic) {
            return TopicBuilder.name(topic).partitions(3).build();
        }
    }
}
