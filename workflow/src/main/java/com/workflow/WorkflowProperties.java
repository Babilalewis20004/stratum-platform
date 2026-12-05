package com.workflow;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param ledgerTopic         the ledger's event topic (its outbox relay publishes there)
 * @param labellingTopic      the labelling platform's event topic (disputed items), in the same envelope
 * @param deadLetterTopic     where records that can never be processed are parked, with the reason in headers
 * @param consumerConcurrency consumer threads; useful up to the topic's partition count
 * @param adminToken          shared secret for {@code /admin/**} (creating tenants)
 */
@ConfigurationProperties("workflow")
public record WorkflowProperties(
        @DefaultValue("ledger.events") String ledgerTopic,
        @DefaultValue("labelling.events") String labellingTopic,
        @DefaultValue("ledger.events.dlt") String deadLetterTopic,
        @DefaultValue("3") int consumerConcurrency,
        String adminToken) {

    public WorkflowProperties {
        if (adminToken == null || adminToken.length() < 16) {
            throw new IllegalArgumentException("workflow.admin-token must be set, at least 16 characters");
        }
    }
}
