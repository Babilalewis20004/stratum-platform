package com.labelling.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.labelling.Api;
import com.labelling.IntegrationTest;
import com.labelling.KafkaTestcontainersConfiguration;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A dispute reaching a real Kafka broker, in the envelope the workflow engine reads. */
@Import(KafkaTestcontainersConfiguration.class)
@TestPropertySource(properties = {"labelling.outbox.publisher=kafka", "labelling.outbox.topic=labelling.events.test"})
class KafkaOutboxIntegrationTest extends IntegrationTest {

    static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired
    KafkaContainer kafka;
    @Autowired
    OutboxRelay relay;

    @Test
    void aDisputeIsPublishedOnceAckedKeyedByItemInTheLedgersEnvelope() {
        String body = """
                {"name": "%s", "kind": "CLASSIFICATION", "labels": ["a", "b"], "overlap": 2, "minAgreement": 0.75}"""
                .formatted(unique("kafka"));
        UUID project = UUID.fromString(api.admin("POST", "/admin/projects", body).expect(201).body().get("id").asString());
        api.importItems(project, "{\"externalId\": \"x\", \"text\": \"a or b\"}").expect(200);
        for (String label : List.of("a", "b")) {
            Api.Labeller l = api.labeller(unique("v"));
            api.submit(api.next(project, l).expect(200).body(), l, "{\"label\": \"" + label + "\"}").expect(201);
        }
        UUID item = jdbc.sql("select id from items where project_id = ?").param(project).query(UUID.class).single();
        UUID eventId = jdbc.sql("select event_id from outbox_events where aggregate_id = ?").param(item).query(UUID.class).single();

        relay.relayBatch(); // the scheduled relay may already have sent it; either way it is sent
        assertThat(jdbc.sql("select published_at is not null from outbox_events where event_id = ?").param(eventId)
                .query(Boolean.class).single()).isTrue();

        ConsumerRecord<String, String> record = consume(item.toString());
        assertThat(new String(record.headers().lastHeader("event-id").value(), StandardCharsets.UTF_8)).isEqualTo(eventId.toString());
        assertThat(new String(record.headers().lastHeader("event-type").value(), StandardCharsets.UTF_8)).isEqualTo("labelling.item.disputed");
        JsonNode envelope = JSON.readTree(record.value());
        assertThat(envelope.get("eventId").asString()).isEqualTo(eventId.toString());
        assertThat(envelope.get("eventType").asString()).isEqualTo("labelling.item.disputed");
        assertThat(envelope.get("aggregateType").asString()).isEqualTo("item");
        assertThat(envelope.get("aggregateId").asString()).isEqualTo(item.toString());
        assertThat(Instant.parse(envelope.get("occurredAt").asString())).isBefore(Instant.now().plusSeconds(1));
        assertThat(envelope.get("payload").get("tie").asBoolean()).isTrue();
        assertThat(envelope.get("payload").get("reason").asString()).isEqualTo("a tie after 2 annotations");
    }

    private ConsumerRecord<String, String> consume(String key) {
        Map<String, Object> config = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(config)) {
            consumer.subscribe(List.of("labelling.events.test"));
            long deadline = System.currentTimeMillis() + 30_000;
            while (System.currentTimeMillis() < deadline) {
                for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(500))) {
                    if (key.equals(r.key())) {
                        return r;
                    }
                }
            }
        }
        throw new AssertionError("no record keyed " + key);
    }
}
