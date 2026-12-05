package com.ledger.outbox;

import static com.ledger.account.Direction.CREDIT;
import static com.ledger.account.Direction.DEBIT;
import static org.assertj.core.api.Assertions.assertThat;

import com.ledger.KafkaTestcontainersConfiguration;
import com.ledger.TestcontainersConfiguration;
import com.ledger.account.Account;
import com.ledger.account.AccountService;
import com.ledger.account.AccountType;
import com.ledger.journal.JournalService;
import com.ledger.journal.Posting;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The outbox relay publishing to a real Kafka broker ({@code ledger.outbox.publisher=kafka}). */
class KafkaOutboxIntegrationTest {

    @Nested
    @SpringBootTest(properties = {"ledger.outbox.publisher=kafka", "ledger.outbox.topic=ledger.events.test"})
    @Import({TestcontainersConfiguration.class, KafkaTestcontainersConfiguration.class})
    class BrokerUp {

        @Autowired
        AccountService accounts;
        @Autowired
        JournalService journal;
        @Autowired
        OutboxRelay relay;
        @Autowired
        JdbcClient jdbc;
        @Autowired
        JsonMapper json;
        @Autowired
        KafkaContainer kafka;

        @Test
        void publishesAnEnvelopeKeyedByAggregateAndMarksItPublishedAfterTheAck() {
            Account cash = accounts.create("Cash", AccountType.ASSET, "GBP", false);
            Account alice = accounts.create("Alice", AccountType.LIABILITY, "GBP", false);
            UUID tx = journal.post(new Posting("KAFKA-1", "to Kafka", "GBP", List.of(
                    new Posting.Leg(cash.getId(), DEBIT, 1234),
                    new Posting.Leg(alice.getId(), CREDIT, 1234)))).transaction().getId();
            UUID eventId = jdbc.sql("select event_id from outbox_events where aggregate_id = ?")
                    .param(tx).query(UUID.class).single();

            drain();

            assertThat(jdbc.sql("select published_at is not null from outbox_events where event_id = ?")
                    .param(eventId).query(Boolean.class).single()).isTrue();

            ConsumerRecord<String, String> record = consumeUntil(r -> r.key().equals(tx.toString()));
            assertThat(header(record, "event-id")).isEqualTo(eventId.toString());
            assertThat(header(record, "event-type")).isEqualTo(JournalService.EVENT_POSTED);

            JsonNode envelope = json.readTree(record.value());
            assertThat(envelope.get("eventId").asString()).isEqualTo(eventId.toString());
            assertThat(envelope.get("eventType").asString()).isEqualTo(JournalService.EVENT_POSTED);
            assertThat(envelope.get("aggregateType").asString()).isEqualTo("JournalTransaction");
            assertThat(envelope.get("aggregateId").asString()).isEqualTo(tx.toString());
            assertThat(Instant.parse(envelope.get("occurredAt").asString())).isBefore(Instant.now().plusSeconds(1));
            JsonNode payload = envelope.get("payload");
            assertThat(payload.get("referenceCode").asString()).isEqualTo("KAFKA-1");
            assertThat(payload.at("/entries/0/amountMinorUnits").asLong()).isEqualTo(1234);
        }

        @Test
        void eventsAboutOneAggregateShareAPartitionInOrder() {
            Account cash = accounts.create("Cash", AccountType.ASSET, "GBP", false);
            Account alice = accounts.create("Alice", AccountType.LIABILITY, "GBP", false);
            UUID tx = journal.post(new Posting("KAFKA-REV", null, "GBP", List.of(
                    new Posting.Leg(cash.getId(), DEBIT, 10),
                    new Posting.Leg(alice.getId(), CREDIT, 10)))).transaction().getId();
            journal.reverse(tx, null, null);

            drain();

            List<ConsumerRecord<String, String>> forTx = new ArrayList<>();
            consumeUntil(r -> {
                if (r.key().equals(tx.toString())) {
                    forTx.add(r);
                }
                return forTx.size() == 2;
            });
            assertThat(forTx).extracting(r -> header(r, "event-type"))
                    .containsExactly(JournalService.EVENT_POSTED, JournalService.EVENT_REVERSED);
            assertThat(forTx.get(0).partition()).isEqualTo(forTx.get(1).partition());
            assertThat(forTx.get(0).offset()).isLessThan(forTx.get(1).offset());
        }

        private void drain() {
            while (relay.relayBatch() > 0) {
                // until the backlog is empty (the scheduled relay may also be publishing)
            }
        }

        private ConsumerRecord<String, String> consumeUntil(java.util.function.Predicate<ConsumerRecord<String, String>> done) {
            Map<String, Object> config = Map.of(
                    ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                    ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID(),
                    ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
            try (KafkaConsumer<String, String> consumer =
                         new KafkaConsumer<>(config, new StringDeserializer(), new StringDeserializer())) {
                consumer.subscribe(List.of("ledger.events.test"));
                long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
                while (System.nanoTime() < deadline) {
                    for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(500))) {
                        if (done.test(r)) {
                            return r;
                        }
                    }
                }
            }
            throw new AssertionError("expected record not seen on the topic within 30 s");
        }
    }

    /** Nothing listens on the bootstrap address: the event must stay in the outbox for a later retry. */
    @Nested
    @SpringBootTest(properties = {
            "ledger.outbox.publisher=kafka",
            "spring.kafka.bootstrap-servers=localhost:1",
            "spring.kafka.producer.properties.max.block.ms=1000",
            "spring.kafka.admin.operation-timeout=1s",
            "spring.kafka.admin.properties.request.timeout.ms=1000",
            "spring.kafka.admin.properties.default.api.timeout.ms=1000",
            "ledger.outbox.send-timeout=2s",
            "ledger.outbox.poll-interval=PT1H"})
    @Import(TestcontainersConfiguration.class)
    class BrokerDown {

        @Autowired
        AccountService accounts;
        @Autowired
        JournalService journal;
        @Autowired
        OutboxRelay relay;
        @Autowired
        JdbcClient jdbc;

        @Test
        void leavesTheEventUnpublishedAndStopsTheBatch() {
            Account cash = accounts.create("Cash", AccountType.ASSET, "GBP", false);
            Account alice = accounts.create("Alice", AccountType.LIABILITY, "GBP", false);
            UUID tx = journal.post(new Posting("KAFKA-DOWN", null, "GBP", List.of(
                    new Posting.Leg(cash.getId(), DEBIT, 1),
                    new Posting.Leg(alice.getId(), CREDIT, 1)))).transaction().getId();

            assertThat(relay.relayBatch()).isZero();

            assertThat(jdbc.sql("select published_at is null from outbox_events where aggregate_id = ?")
                    .param(tx).query(Boolean.class).single()).isTrue();
        }
    }

    private static String header(ConsumerRecord<String, String> r, String name) {
        return new String(r.headers().lastHeader(name).value(), StandardCharsets.UTF_8);
    }
}
