package com.ledger.idempotency;

import java.time.Duration;
import java.time.OffsetDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Deletes idempotency keys older than the retention window; clients must not retry after it. */
@Component
public class IdempotencyKeyPurger {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyKeyPurger.class);

    private final JdbcClient jdbc;
    private final Duration ttl;

    public IdempotencyKeyPurger(JdbcClient jdbc, @Value("${ledger.idempotency.ttl:PT24H}") Duration ttl) {
        this.jdbc = jdbc;
        this.ttl = ttl;
    }

    @Scheduled(fixedDelayString = "${ledger.idempotency.purge-interval:PT1H}")
    public int purgeExpired() {
        int deleted = jdbc.sql("delete from idempotency_keys where created_at < ?")
                .param(OffsetDateTime.now().minus(ttl))
                .update();
        if (deleted > 0) {
            log.info("Purged {} expired idempotency keys", deleted);
        }
        return deleted;
    }
}
