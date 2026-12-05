package com.workflow.event;

import static com.workflow.engine.InstanceRuntime.ts;

import com.workflow.WorkflowProperties;
import com.workflow.instance.InstanceCommands.StateConflictException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The dead-letter topic, for the operator: what was parked and why, and replaying it once the
 * cause is fixed (a bug deployed, a definition corrected).
 *
 * <p>Replaying republishes the original record to the topic it came from, with its original key
 * (so it lands on its aggregate's partition). That is safe however often it happens: the inbox
 * processes each event ID once, so an event that did get through, or one replayed twice, has no
 * second effect. Every replay is logged, and replaying a record again needs {@code force}.
 */
@Service
public class DeadLetters {

    public record DeadLetter(int partition, long offset, String key, OffsetDateTime parkedAt, String originalTopic,
                             Integer originalPartition, Long originalOffset, String exception, String reason,
                             UUID eventId, String eventType, int replays, String lastReplayedBy) {}

    public record Replayed(int partition, long offset, UUID eventId, String toTopic, int toPartition, long toOffset) {}

    private static final Duration READ_TIMEOUT = Duration.ofSeconds(10);

    private final ConsumerFactory<Object, Object> consumers;
    private final KafkaTemplate<Object, Object> kafka;
    private final JdbcClient jdbc;
    private final WorkflowProperties props;
    private final JsonMapper json;
    private final Clock clock;
    private final com.workflow.metrics.WorkflowMetrics metrics;

    public DeadLetters(ConsumerFactory<Object, Object> consumers, KafkaTemplate<Object, Object> kafka, JdbcClient jdbc,
            WorkflowProperties props, JsonMapper json, Clock clock, com.workflow.metrics.WorkflowMetrics metrics) {
        this.metrics = metrics;
        this.consumers = consumers;
        this.kafka = kafka;
        this.jdbc = jdbc;
        this.props = props;
        this.json = json;
        this.clock = clock;
    }

    /** The newest {@code limit} parked records, newest first. */
    public List<DeadLetter> list(int limit) {
        List<ConsumerRecord<Object, Object>> all = readAll();
        Map<String, ReplayLog> replays = replayCounts();
        return all.stream()
                .sorted(Comparator.comparing((ConsumerRecord<Object, Object> r) -> r.timestamp()).reversed())
                .limit(limit)
                .map(r -> describe(r, replays.getOrDefault(r.partition() + "@" + r.offset(), ReplayLog.NONE)))
                .toList();
    }

    /** {@code by}: the operator, recorded with the replay. */
    public Replayed replay(int partition, long offset, boolean force, String by) {
        if (!force && replayCounts().containsKey(partition + "@" + offset)) {
            throw new StateConflictException("Dead letter " + partition + "@" + offset
                    + " was already replayed. Replay it again with force=true (the inbox ignores events it has processed).");
        }
        return republish(read(partition, offset), by);
    }

    /** Every parked record that has never been replayed, oldest first. */
    public List<Replayed> replayAll(String by) {
        Map<String, ReplayLog> replays = replayCounts();
        List<Replayed> out = new ArrayList<>();
        for (ConsumerRecord<Object, Object> r : readAll()) {
            if (!replays.containsKey(r.partition() + "@" + r.offset())) {
                out.add(republish(r, by));
            }
        }
        return out;
    }

    private Replayed republish(ConsumerRecord<Object, Object> r, String by) {
        String topic = header(r, KafkaHeaders.DLT_ORIGINAL_TOPIC);
        if (topic == null) {
            topic = props.ledgerTopic();
        }
        RecordHeaders headers = new RecordHeaders();
        for (Header h : r.headers()) {
            if (!h.key().startsWith("kafka_dlt-")) {
                headers.add(h); // the ledger's own headers (event-id, event-type), not the parking reasons
            }
        }
        headers.add("replayed-from", (props.deadLetterTopic() + "-" + r.partition() + "@" + r.offset()).getBytes(StandardCharsets.UTF_8));
        RecordMetadata sent;
        try {
            sent = kafka.send(new ProducerRecord<>(topic, null, r.key(), r.value(), headers)).get(10, TimeUnit.SECONDS).getRecordMetadata();
        } catch (Exception e) {
            throw new IllegalStateException("Could not republish " + r.partition() + "@" + r.offset() + " to " + topic + ": " + e.getMessage(), e);
        }
        UUID eventId = eventId(r);
        jdbc.sql("""
                        insert into dead_letter_replays (dlt_partition, dlt_offset, event_id, to_topic, to_partition, to_offset, replayed_at, replayed_by)
                        values (?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(r.partition(), r.offset(), eventId, topic, sent.partition(), sent.offset(), ts(clock.instant()), by)
                .update();
        metrics.deadLetter("replayed");
        return new Replayed(r.partition(), r.offset(), eventId, topic, sent.partition(), sent.offset());
    }

    private List<ConsumerRecord<Object, Object>> readAll() {
        try (Consumer<Object, Object> c = consumers.createConsumer("workflow-dlt-browser", "dlt-browser", null)) {
            List<TopicPartition> parts = c.partitionsFor(props.deadLetterTopic()).stream()
                    .map(p -> new TopicPartition(p.topic(), p.partition())).toList();
            c.assign(parts);
            c.seekToBeginning(parts);
            Map<TopicPartition, Long> end = c.endOffsets(parts);
            List<ConsumerRecord<Object, Object>> out = new ArrayList<>();
            Instant deadline = Instant.now().plus(READ_TIMEOUT);
            while (parts.stream().anyMatch(p -> c.position(p) < end.get(p))) {
                if (Instant.now().isAfter(deadline)) {
                    throw new IllegalStateException("Timed out reading " + props.deadLetterTopic());
                }
                for (ConsumerRecord<Object, Object> r : c.poll(Duration.ofMillis(200))) {
                    if (r.offset() < end.get(new TopicPartition(r.topic(), r.partition()))) {
                        out.add(r);
                    }
                }
            }
            return out;
        }
    }

    private ConsumerRecord<Object, Object> read(int partition, long offset) {
        try (Consumer<Object, Object> c = consumers.createConsumer("workflow-dlt-browser", "dlt-browser", null)) {
            TopicPartition tp = new TopicPartition(props.deadLetterTopic(), partition);
            if (c.partitionsFor(props.deadLetterTopic()).stream().noneMatch(p -> p.partition() == partition)) {
                throw new NoSuchElementException("No partition " + partition + " in " + props.deadLetterTopic() + ".");
            }
            c.assign(List.of(tp));
            long end = c.endOffsets(List.of(tp)).get(tp);
            long begin = c.beginningOffsets(List.of(tp)).get(tp);
            if (offset < begin || offset >= end) {
                throw new NoSuchElementException("No dead letter at " + partition + "@" + offset + ".");
            }
            c.seek(tp, offset);
            Instant deadline = Instant.now().plus(READ_TIMEOUT);
            while (Instant.now().isBefore(deadline)) {
                for (ConsumerRecord<Object, Object> r : c.poll(Duration.ofMillis(200))) {
                    if (r.offset() == offset) {
                        return r;
                    }
                }
            }
            throw new IllegalStateException("Timed out reading " + partition + "@" + offset);
        }
    }

    private DeadLetter describe(ConsumerRecord<Object, Object> r, ReplayLog replays) {
        String value = r.value() == null ? null : r.value().toString();
        String eventType = null;
        try {
            JsonNode n = value == null ? null : json.readTree(value);
            eventType = n != null && n.hasNonNull("eventType") ? n.get("eventType").asString() : null;
        } catch (RuntimeException ignored) {
            // malformed: that is probably why it is here
        }
        return new DeadLetter(r.partition(), r.offset(), r.key() == null ? null : r.key().toString(),
                OffsetDateTime.ofInstant(Instant.ofEpochMilli(r.timestamp()), ZoneOffset.UTC),
                header(r, KafkaHeaders.DLT_ORIGINAL_TOPIC), intHeader(r, KafkaHeaders.DLT_ORIGINAL_PARTITION),
                longHeader(r, KafkaHeaders.DLT_ORIGINAL_OFFSET), header(r, KafkaHeaders.DLT_EXCEPTION_FQCN),
                header(r, KafkaHeaders.DLT_EXCEPTION_MESSAGE), eventId(r), eventType, replays.count(), replays.lastBy());
    }

    private UUID eventId(ConsumerRecord<Object, Object> r) {
        try {
            JsonNode n = json.readTree(r.value().toString());
            return UUID.fromString(n.get("eventId").asString());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private record ReplayLog(int count, String lastBy) {
        static final ReplayLog NONE = new ReplayLog(0, null);
    }

    private Map<String, ReplayLog> replayCounts() {
        Map<String, ReplayLog> out = new HashMap<>();
        jdbc.sql("""
                        select dlt_partition, dlt_offset, count(*) as n,
                               (array_agg(replayed_by order by id desc))[1] as last_by
                          from dead_letter_replays group by dlt_partition, dlt_offset""")
                .query((rs, i) -> out.put(rs.getInt(1) + "@" + rs.getLong(2), new ReplayLog(rs.getInt(3), rs.getString(4))))
                .list();
        return out;
    }

    private static String header(ConsumerRecord<?, ?> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    private static Integer intHeader(ConsumerRecord<?, ?> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null || h.value().length != 4 ? null : ByteBuffer.wrap(h.value()).getInt();
    }

    private static Long longHeader(ConsumerRecord<?, ?> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null || h.value().length != 8 ? null : ByteBuffer.wrap(h.value()).getLong();
    }
}
