package com.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;
import tools.jackson.databind.JsonNode;

/**
 * The operator's view of the dead-letter topic, and replaying parked records once their cause is
 * fixed. Records are parked here directly, the way the error handler parks them, so each test
 * controls why.
 */
class DeadLetterIntegrationTest extends IntegrationTest {

    static final String TOPIC = "ledger.events";
    static final String DLT = TOPIC + ".dlt";
    static final Duration WAIT = Duration.ofSeconds(30);
    static final String QUICK = """
            {"name": "quick",
             "trigger": {"event": "journal.transaction.posted"},
             "steps": [{"id": "done", "type": "end"}]}""";

    @Autowired
    KafkaTemplate<Object, Object> kafka;

    Api api;
    String tenant;
    String marker = "m-" + UUID.randomUUID();

    @BeforeEach
    void setUp() {
        api = api();
        tenant = api.tenant("dlt-" + UUID.randomUUID());
        upload(tenant, scoped(QUICK, marker));
    }

    @Test
    void aParkedEventIsListedWithWhyAndCanBeReplayedOnceItsCauseIsFixed() {
        UUID tx = UUID.randomUUID();
        String envelope = envelope(tx);
        UUID eventId = eventId(envelope);
        long offset = park(tx.toString(), envelope, "simulated bug in a release since fixed");

        JsonNode parked = find(offset);
        assertThat(parked.get("reason").asString()).isEqualTo("simulated bug in a release since fixed");
        assertThat(parked.get("exception").asString()).isEqualTo("java.lang.IllegalStateException");
        assertThat(parked.get("originalTopic").asString()).isEqualTo(TOPIC);
        assertThat(parked.get("originalOffset").asLong()).isEqualTo(42);
        assertThat(parked.get("eventId").asString()).isEqualTo(eventId.toString());
        assertThat(parked.get("eventType").asString()).isEqualTo("journal.transaction.posted");
        assertThat(parked.get("replays").asInt()).isZero();
        assertThat(instancesOf(eventId)).isZero();

        Api.Response replayed = api.admin("POST", "/admin/dead-letters/0/" + offset + "/replay", null);
        assertThat(replayed.status()).as(replayed.raw().body()).isEqualTo(202);
        assertThat(replayed.body().get("toTopic").asString()).isEqualTo(TOPIC);
        await().atMost(WAIT).until(() -> instancesOf(eventId) == 1);

        // Again: refused without force; with force, harmless (the inbox has seen this event).
        assertThat(api.admin("POST", "/admin/dead-letters/0/" + offset + "/replay", null).status()).isEqualTo(409);
        // This time an operator signed in to the ledger, who is recorded by name.
        Api.Response forced = api.send("POST", "/admin/dead-letters/0/" + offset + "/replay?force=true", null,
                "Authorization", "Bearer " + OperatorAndMetricsIntegrationTest.operator("olga"));
        assertThat(forced.status()).isEqualTo(202);
        assertThat(jdbc.sql("select replayed_by from dead_letter_replays where dlt_partition = 0 and dlt_offset = ? order by id")
                .param(offset).query(String.class).list()).containsExactly("admin-token", "olga");
        UUID sentinel = eventId(publishOnKey(tx.toString(), envelope(tx))); // same key, so read after the replay
        await().atMost(WAIT).until(() -> instancesOf(sentinel) == 1);
        assertThat(instancesOf(eventId)).as("replayed twice, started once").isOne();
        assertThat(find(offset).get("replays").asInt()).isEqualTo(2);
        assertThat(find(offset).get("lastReplayedBy").asString()).isEqualTo("olga");
    }

    @Test
    void aRecordThatIsStillBrokenIsParkedAgain() {
        String key = "broken-" + UUID.randomUUID();
        long offset = park(key, "{still not json", "not a ledger event envelope");

        assertThat(api.admin("POST", "/admin/dead-letters/0/" + offset + "/replay", null).status()).isEqualTo(202);

        await().atMost(WAIT).until(() -> api.admin("GET", "/admin/dead-letters?limit=500", null).body().valueStream()
                .filter(d -> key.equals(d.get("key").asString())).count() == 2);
    }

    @Test
    void replayAllReplaysWhatWasNeverReplayed() {
        UUID tx = UUID.randomUUID();
        String envelope = envelope(tx);
        long offset = park(tx.toString(), envelope, "simulated bug");

        JsonNode first = api.admin("POST", "/admin/dead-letters/replay", null).body().get("replayed");
        assertThat(first.valueStream().map(r -> r.get("offset").asLong())).contains(offset);
        await().atMost(WAIT).until(() -> instancesOf(eventId(envelope)) == 1);

        JsonNode second = api.admin("POST", "/admin/dead-letters/replay", null).body().get("replayed");
        assertThat(second.valueStream().map(r -> r.get("offset").asLong())).doesNotContain(offset);
    }

    @Test
    void onlyTheOperatorMaySeeOrReplayDeadLetters() {
        assertThat(api.get("/admin/dead-letters", tenant).status()).isEqualTo(401);
        assertThat(api.admin("POST", "/admin/dead-letters/0/999999999/replay", null).status()).isEqualTo(404);
    }

    /** Puts a record on the dead-letter topic with the headers the error handler adds. Returns its offset. */
    long park(String key, String value, String reason) {
        RecordHeaders headers = new RecordHeaders();
        headers.add("kafka_dlt-original-topic", TOPIC.getBytes(StandardCharsets.UTF_8));
        headers.add("kafka_dlt-original-partition", ByteBuffer.allocate(4).putInt(0).array());
        headers.add("kafka_dlt-original-offset", ByteBuffer.allocate(8).putLong(42).array());
        headers.add("kafka_dlt-exception-fqcn", "java.lang.IllegalStateException".getBytes(StandardCharsets.UTF_8));
        headers.add("kafka_dlt-exception-message", reason.getBytes(StandardCharsets.UTF_8));
        return kafka.send(new ProducerRecord<>(DLT, 0, key, value, headers)).join().getRecordMetadata().offset();
    }

    String publishOnKey(String key, String envelope) {
        kafka.send(TOPIC, key, envelope).join();
        return envelope;
    }

    JsonNode find(long offset) {
        for (JsonNode d : api.admin("GET", "/admin/dead-letters?limit=500", null).body()) {
            if (d.get("partition").asInt() == 0 && d.get("offset").asLong() == offset) {
                return d;
            }
        }
        throw new AssertionError("dead letter 0@" + offset + " not listed");
    }

    long instancesOf(UUID eventId) {
        return jdbc.sql("select count(*) from workflow_instances where event_id = ?").param(eventId).query(Long.class).single();
    }

    String envelope(UUID tx) {
        return """
                {"eventId": "%s", "eventType": "journal.transaction.posted", "aggregateType": "JournalTransaction",
                 "aggregateId": "%s", "occurredAt": "%s",
                 "payload": {"id": "%s", "referenceCode": "T-1", "currency": "GBP", "status": "POSTED", "description": "%s",
                             "entries": [{"accountId": "%s", "direction": "DEBIT", "amountMinorUnits": 0},
                                         {"accountId": "%s", "direction": "CREDIT", "amountMinorUnits": 0}]}}"""
                .formatted(UUID.randomUUID(), tx, Instant.now(), tx, marker, UUID.randomUUID(), UUID.randomUUID());
    }

    UUID eventId(String envelope) {
        return UUID.fromString(json.readTree(envelope).get("eventId").asString());
    }
}
