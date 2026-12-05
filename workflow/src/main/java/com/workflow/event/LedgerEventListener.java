package com.workflow.event;

import com.workflow.db.DbScope;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Consumes the ledger's events, and the labelling platform's, which use the same envelope. A
 * topic that doesn't exist yet (the labelling platform not deployed) is only a warning in the
 * log; its records are read once it appears. Offsets are committed per record, after {@link EventIntake}'s
 * transaction commits ({@code ack-mode: record}). Failures are handled by
 * {@link KafkaConfig#errorHandler}: retried, or parked on the dead-letter topic.
 */
@Component
public class LedgerEventListener {

    private final EventIntake intake;
    private final JsonMapper json;

    public LedgerEventListener(EventIntake intake, JsonMapper json) {
        this.intake = intake;
        this.json = json;
    }

    // idIsGroup = false: the consumer group is spring.kafka.consumer.group-id (workflow-engine), not this id.
    @KafkaListener(id = "ledger-events", idIsGroup = false, topics = {"${workflow.ledger-topic}", "${workflow.labelling-topic}"},
            concurrency = "${workflow.consumer-concurrency}")
    public void onEvent(ConsumerRecord<String, String> record) {
        LedgerEvent event = LedgerEvent.parse(record.value(), json);
        // An event may start instances for any tenant.
        DbScope.asSystem(() -> intake.accept(event, record.topic(), record.partition(), record.offset()));
    }
}
