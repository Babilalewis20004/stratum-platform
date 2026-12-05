package com.workflow.event;

import com.workflow.WorkflowProperties;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

/**
 * What happens when an event can't be processed:
 * <ul>
 *   <li><b>Malformed</b> (not a ledger envelope): straight to the dead-letter topic. Retrying
 *       cannot fix it, and blocking the partition behind it would stall every later event.</li>
 *   <li><b>The database is unavailable</b>: retried with backoff (up to 30 s apart) for as long
 *       as it takes. The partition waits, which keeps events in order, and nothing is lost.</li>
 *   <li><b>Anything else</b> (a bug, say): three tries, then the dead-letter topic, so one bad
 *       event can't stop the engine. The record keeps its original topic, partition, offset and
 *       the exception in headers, ready to be replayed once fixed.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class KafkaConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaConfig.class);

    @Bean
    NewTopic deadLetterTopic(WorkflowProperties props) {
        return TopicBuilder.name(props.deadLetterTopic()).partitions(1).build();
    }

    @Bean
    DefaultErrorHandler errorHandler(KafkaTemplate<Object, Object> kafka, WorkflowProperties props,
            com.workflow.metrics.WorkflowMetrics metrics) {
        DeadLetterPublishingRecoverer toDlt = new DeadLetterPublishingRecoverer(kafka,
                (record, e) -> new TopicPartition(props.deadLetterTopic(), 0));
        DefaultErrorHandler handler = new DefaultErrorHandler((record, e) -> {
            log.error("Parking {}-{}@{} on {}: {}", record.topic(), record.partition(), record.offset(),
                    props.deadLetterTopic(), e.getMessage());
            toDlt.accept(record, e);
            metrics.deadLetter("parked");
        }, new FixedBackOff(500, 2));

        ExponentialBackOff untilTheDatabaseIsBack = new ExponentialBackOff(500, 2);
        untilTheDatabaseIsBack.setMaxInterval(30_000);
        handler.setBackOffFunction((record, e) -> databaseDown(e) ? untilTheDatabaseIsBack : null);
        handler.addNotRetryableExceptions(LedgerEvent.MalformedEventException.class);
        return handler;
    }

    private static boolean databaseDown(Exception e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof DataAccessResourceFailureException || t instanceof TransientDataAccessException
                    || t instanceof CannotCreateTransactionException) {
                return true;
            }
        }
        return false;
    }
}
