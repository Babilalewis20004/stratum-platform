package com.gateway.upstream;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The circuit breaker in front of the ledger. Per-route response timeouts are set on the routes
 * themselves (application.yml); the breaker's own time limit is only a backstop above the
 * longest of them.
 *
 * @param slidingWindow        how many recent calls the failure rate is computed over
 * @param minimumCalls         calls needed in the window before the breaker may open
 * @param failureRatePercent   failure rate at which it opens
 * @param openFor              how long it stays open (requests answered 503 at once) before
 *                             letting a few trial calls through
 * @param halfOpenCalls        trial calls; if enough succeed it closes, otherwise reopens
 * @param timeLimit            backstop timeout for a whole call, above every route timeout
 */
@ConfigurationProperties("gateway.upstream.circuit-breaker")
public record UpstreamProperties(
        @DefaultValue("20") int slidingWindow,
        @DefaultValue("10") int minimumCalls,
        @DefaultValue("50") float failureRatePercent,
        @DefaultValue("10s") Duration openFor,
        @DefaultValue("3") int halfOpenCalls,
        @DefaultValue("70s") Duration timeLimit) {

    public static final String LEDGER = "ledger";
}
