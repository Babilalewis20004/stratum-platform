package com.ledger.outbox;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Publishes an outbox event to Kafka and waits for the broker's acknowledgement, so the relay
 * marks the row published only once the event is durably on the topic ({@code acks=all},
 * idempotent producer). If the send fails or times out it throws, and the relay retries the
 * row later: delivery is at-least-once, and consumers de-duplicate on {@code eventId}.
 *
 * <p>The record key is the aggregate ID, so every event about one transaction or settlement
 * lands on one partition, in order. The value is a self-describing envelope:
 *
 * <pre>
 * {"eventId": "…", "eventType": "journal.transaction.posted", "aggregateType": "transaction",
 *  "aggregateId": "…", "occurredAt": "2026-12-05T16:00:00Z", "payload": { … }}
 * </pre>
 *
 * {@code eventId} and {@code eventType} are repeated as headers, so a consumer can route or
 * skip a record without parsing it.
 */
class KafkaOutboxPublisher implements OutboxPublisher {

    static final String HEADER_EVENT_ID = "event-id";
    static final String HEADER_EVENT_TYPE = "event-type";

    private final KafkaTemplate<String, String> kafka;
    private final JsonMapper json;
    private final String topic;
    private final Duration timeout;

    KafkaOutboxPublisher(KafkaTemplate<String, String> kafka, JsonMapper json, String topic, Duration timeout) {
        this.kafka = kafka;
        this.json = json;
        this.topic = topic;
        this.timeout = timeout;
    }

    @Override
    public void publish(OutboxEvent event) {
        ObjectNode envelope = json.createObjectNode();
        envelope.put("eventId", event.eventId().toString());
        envelope.put("eventType", event.eventType());
        envelope.put("aggregateType", event.aggregateType());
        envelope.put("aggregateId", event.aggregateId().toString());
        envelope.put("occurredAt", event.createdAt().toInstant().toString());
        envelope.set("payload", json.readTree(event.payload()));

        ProducerRecord<String, String> record =
                new ProducerRecord<>(topic, event.aggregateId().toString(), json.writeValueAsString(envelope));
        record.headers().add(HEADER_EVENT_ID, event.eventId().toString().getBytes(StandardCharsets.UTF_8));
        record.headers().add(HEADER_EVENT_TYPE, event.eventType().getBytes(StandardCharsets.UTF_8));

        try {
            kafka.send(record).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted publishing event " + event.eventId(), e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Kafka did not acknowledge event " + event.eventId(), e);
        }
    }
}
