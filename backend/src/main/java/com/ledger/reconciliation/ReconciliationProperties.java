package com.ledger.reconciliation;

import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param maxCsvRows        hard cap per uploaded file
 * @param dateWindowDays    amount+date matching tolerance, in days either side of the settlement date
 * @param webhookSecrets    HMAC secret per settlement source; a source without a secret can't post webhooks
 * @param webhookTolerance  max clock skew / age accepted for a webhook timestamp (replay protection)
 */
@ConfigurationProperties("ledger.reconciliation")
public record ReconciliationProperties(
        @DefaultValue("10000") int maxCsvRows,
        @DefaultValue("2") int dateWindowDays,
        Map<String, String> webhookSecrets,
        @DefaultValue("PT5M") Duration webhookTolerance) {

    public ReconciliationProperties {
        webhookSecrets = webhookSecrets == null ? Map.of() : Map.copyOf(webhookSecrets);
    }
}
