package com.workflow.engine;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param schedulerEnabled poll for due instances in the background (tests switch it off and drive the engine directly)
 * @param pollInterval     how often to look for due instances
 * @param workers          instances run in parallel by this node
 * @param lease            how long a claim lasts; a worker that dies loses its instances after this
 * @param maxStepsPerClaim steps run in one go before the instance is put back in the queue (fairness)
 * @param maxAttempts      tries of a failing step (a ledger call, say) before the instance fails
 * @param initialBackoff   wait before the second try; doubled each time, up to maxBackoff
 * @param wakeUp           claim as soon as work arrives (an event, a decision, a freed worker during a
 *                         backlog) instead of only every pollInterval; off trades latency for fewer claim queries
 */
@ConfigurationProperties("workflow.engine")
public record EngineProperties(
        @DefaultValue("true") boolean schedulerEnabled,
        @DefaultValue("500ms") Duration pollInterval,
        @DefaultValue("4") int workers,
        @DefaultValue("60s") Duration lease,
        @DefaultValue("50") int maxStepsPerClaim,
        @DefaultValue("6") int maxAttempts,
        @DefaultValue("1s") Duration initialBackoff,
        @DefaultValue("5m") Duration maxBackoff,
        @DefaultValue("false") boolean wakeUp) {

    /** Backoff before attempt n+1, after n failures: initial * 2^(n-1), capped. */
    public Duration backoff(int failures) {
        long ms = initialBackoff.toMillis() << Math.min(Math.max(failures - 1, 0), 20);
        return Duration.ofMillis(Math.min(ms, maxBackoff.toMillis()));
    }
}
