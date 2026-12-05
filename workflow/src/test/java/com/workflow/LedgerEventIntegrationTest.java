package com.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.workflow.Api.Response;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.JsonNode;

/**
 * Ledger events published to Kafka, consumed by the engine. Envelopes are produced the way the
 * ledger's outbox relay does: key = aggregate ID, value = the JSON envelope.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LedgerEventIntegrationTest {

    static final String TOPIC = "ledger.events";
    static final Duration WAIT = Duration.ofSeconds(30);

    @Value("${local.server.port}")
    int port;
    @Autowired
    KafkaTemplate<Object, Object> kafka;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    KafkaContainer broker;

    Api api;
    String acme;
    String globex;

    @BeforeEach
    void tenants() {
        api = new Api(port);
        acme = api.tenant("acme-" + UUID.randomUUID());
        globex = api.tenant("globex-" + UUID.randomUUID());
    }

    @Test
    void aMatchingEventStartsAnInstanceForEachTenantWhoseConditionsHold() {
        upload(acme, review("big-transfer", 100_000));      // 1,000.00
        upload(globex, review("huge-transfer", 1_000_000)); // 10,000.00

        UUID tx = UUID.randomUUID();
        UUID eventId = publish(posted(tx, 150_000));
        awaitProcessed(eventId);

        Response acmeInstances = api.get("/api/v1/instances", acme);
        assertThat(acmeInstances.body().get("items")).singleElement().satisfies(i -> {
            assertThat(i.get("definitionName").asString()).isEqualTo("big-transfer");
            assertThat(i.get("definitionVersion").asInt()).isEqualTo(1);
            assertThat(i.get("status").asString()).isEqualTo("PENDING");
            assertThat(i.get("currentStep").asString()).isEqualTo("review");
            assertThat(i.get("eventId").asString()).isEqualTo(eventId.toString());
            assertThat(i.get("eventType").asString()).isEqualTo("journal.transaction.posted");
            assertThat(i.get("aggregateId").asString()).isEqualTo(tx.toString());
        });
        assertThat(api.get("/api/v1/instances", globex).body().get("items")).isEmpty();

        String id = acmeInstances.body().at("/items/0/id").asString();
        assertThat(api.get("/api/v1/instances/" + id, acme).status()).isEqualTo(200);
        assertThat(api.get("/api/v1/instances/" + id, globex).status()).as("another tenant's instance").isEqualTo(404);
    }

    @Test
    void aRedeliveredEventHasItsEffectOnce() {
        upload(acme, review("big-transfer", 100_000));
        String envelope = posted(UUID.randomUUID(), 200_000);
        UUID eventId = UUID.fromString(json(envelope).get("eventId").asString());

        // At-least-once delivery: the same event three times (e.g. the relay crashed after the
        // broker's ack but before marking the row published).
        for (int i = 0; i < 3; i++) {
            send(envelope);
        }
        // Sent after the duplicates, on the same partition: once it is processed, so are they.
        UUID marker = publishOnSameKeyAs(envelope, posted(UUID.randomUUID(), 1));
        awaitProcessed(marker);

        assertThat(count("select count(*) from inbox_events where event_id = ?", eventId)).isOne();
        // Other tests' tenants may also match this event: count this tenant's instances only.
        assertThat(api.get("/api/v1/instances?limit=100", acme).body().get("items"))
                .filteredOn(i -> i.get("eventId").asString().equals(eventId.toString()))
                .hasSize(1);
        assertThat(count("select instances_started from inbox_events where event_id = ?", eventId))
                .isEqualTo(count("select count(*) from workflow_instances where event_id = ?", eventId));
    }

    @Test
    void aMalformedRecordIsParkedOnTheDeadLetterTopicAndLaterEventsStillFlow() {
        String key = UUID.randomUUID().toString();
        kafka.send(TOPIC, key, "{not json").join();
        kafka.send(TOPIC, key, "{\"eventId\": \"not-a-uuid\"}").join();
        UUID after = UUID.randomUUID();
        String good = posted(after, 5);
        kafka.send(TOPIC, key, good).join();

        awaitProcessed(UUID.fromString(json(good).get("eventId").asString()));

        List<ConsumerRecord<String, String>> parked = deadLetters(key, 2);
        assertThat(parked).extracting(ConsumerRecord::value).containsExactly("{not json", "{\"eventId\": \"not-a-uuid\"}");
        ConsumerRecord<String, String> first = parked.getFirst();
        assertThat(header(first, "kafka_dlt-original-topic")).isEqualTo(TOPIC);
        assertThat(header(first, "kafka_dlt-exception-message")).contains("not a ledger event envelope");
    }

    @Test
    void instancesKeepTheVersionTheyStartedOnAndOnlyTheNewestVersionFires() {
        upload(acme, review("big-transfer", 100_000));
        UUID e1 = publish(posted(UUID.randomUUID(), 100_000));
        awaitProcessed(e1);

        // v2 raises the threshold: a 1,000.00 transfer no longer qualifies.
        upload(acme, review("big-transfer", 500_000));
        UUID e2 = publish(posted(UUID.randomUUID(), 100_000));
        UUID e3 = publish(posted(UUID.randomUUID(), 600_000));
        awaitProcessed(e2);
        awaitProcessed(e3);

        JsonNode items = api.get("/api/v1/instances", acme).body().get("items");
        assertThat(items).extracting(i -> i.get("eventId").asString() + "@v" + i.get("definitionVersion").asInt())
                .containsExactly(e3 + "@v2", e1 + "@v1");
    }

    @Test
    void aDefinitionWhoseNewestVersionListensForAnotherEventNoLongerFires() {
        upload(acme, review("big-transfer", 1));
        upload(acme, """
                {"name": "big-transfer", "trigger": {"event": "settlement.matched"},
                 "steps": [{"id": "done", "type": "end"}]}""");

        UUID e = publish(posted(UUID.randomUUID(), 100_000));
        awaitProcessed(e);

        assertThat(api.get("/api/v1/instances", acme).body().get("items")).isEmpty();
    }

    @Test
    void listsInstancesNewestFirstInPages() {
        upload(acme, review("big-transfer", 1));
        UUID last = null;
        for (int i = 0; i < 5; i++) {
            last = publish(posted(UUID.randomUUID(), 10 + i));
        }
        awaitProcessed(last);
        await().atMost(WAIT).until(() -> api.get("/api/v1/instances?limit=100", acme).body().get("items").size() == 5);

        Response page1 = api.get("/api/v1/instances?limit=2", acme);
        Response page2 = api.get("/api/v1/instances?limit=2&cursor=" + page1.body().get("nextCursor").asString(), acme);
        Response page3 = api.get("/api/v1/instances?limit=2&cursor=" + page2.body().get("nextCursor").asString(), acme);

        assertThat(page1.body().get("items")).hasSize(2);
        assertThat(page2.body().get("items")).hasSize(2);
        assertThat(page3.body().get("items")).hasSize(1);
        assertThat(page3.body().get("nextCursor").isNull()).isTrue();
        assertThat(api.get("/api/v1/instances?status=DONE", acme).status()).isEqualTo(400);
        assertThat(api.get("/api/v1/instances?cursor=garbage", acme).status()).isEqualTo(400);
    }

    // --- helpers ------------------------------------------------------------------------------

    static String review(String name, long minMinorUnits) {
        return """
                {"name": "%s",
                 "trigger": {"event": "journal.transaction.posted",
                             "when": [{"path": "/entries/0/amountMinorUnits", "op": "gte", "value": %d}]},
                 "steps": [
                   {"id": "review", "type": "approval", "on": {"approved": "done", "rejected": "reverse"}},
                   {"id": "reverse", "type": "ledger.reverse", "next": "done"},
                   {"id": "done", "type": "end"}]}""".formatted(name, minMinorUnits);
    }

    /** A journal.transaction.posted envelope, as the ledger publishes it. */
    static String posted(UUID tx, long amount) {
        return """
                {"eventId": "%s", "eventType": "journal.transaction.posted", "aggregateType": "JournalTransaction",
                 "aggregateId": "%s", "occurredAt": "%s",
                 "payload": {"id": "%s", "referenceCode": "T-1", "currency": "GBP", "status": "POSTED",
                             "entries": [{"accountId": "%s", "direction": "DEBIT", "amountMinorUnits": %d},
                                         {"accountId": "%s", "direction": "CREDIT", "amountMinorUnits": %d}]}}"""
                .formatted(UUID.randomUUID(), tx, Instant.now(), tx, UUID.randomUUID(), amount, UUID.randomUUID(), amount);
    }

    void upload(String apiKey, String definition) {
        Response r = api.post("/api/v1/definitions", definition, apiKey);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
    }

    UUID publish(String envelope) {
        send(envelope);
        return UUID.fromString(json(envelope).get("eventId").asString());
    }

    UUID publishOnSameKeyAs(String earlier, String envelope) {
        kafka.send(TOPIC, json(earlier).get("aggregateId").asString(), envelope).join();
        return UUID.fromString(json(envelope).get("eventId").asString());
    }

    void send(String envelope) {
        kafka.send(TOPIC, json(envelope).get("aggregateId").asString(), envelope).join();
    }

    void awaitProcessed(UUID eventId) {
        await().atMost(WAIT).until(() -> count("select count(*) from inbox_events where event_id = ?", eventId) == 1);
    }

    long count(String sql, Object param) {
        return jdbc.sql(sql).param(param).query(Long.class).single();
    }

    List<ConsumerRecord<String, String>> deadLetters(String key, int expected) {
        Map<String, Object> config = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "dlt-check-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(config, new StringDeserializer(), new StringDeserializer())) {
            c.subscribe(List.of(TOPIC + ".dlt"));
            List<ConsumerRecord<String, String>> found = new java.util.ArrayList<>();
            long deadline = System.nanoTime() + WAIT.toNanos();
            while (found.size() < expected && System.nanoTime() < deadline) {
                for (ConsumerRecord<String, String> r : c.poll(Duration.ofMillis(500))) {
                    if (key.equals(r.key())) {
                        found.add(r);
                    }
                }
            }
            return found;
        }
    }

    static String header(ConsumerRecord<String, String> r, String name) {
        return new String(r.headers().lastHeader(name).value(), StandardCharsets.UTF_8);
    }

    static JsonNode json(String s) {
        return tools.jackson.databind.json.JsonMapper.builder().build().readTree(s);
    }
}
