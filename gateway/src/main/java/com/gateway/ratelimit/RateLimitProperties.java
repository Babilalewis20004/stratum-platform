package com.gateway.ratelimit;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Rate-limit settings. A <em>policy</em> is a named list of limits that a request must all
 * pass; a route picks one with {@code - RateLimit=<policy>}. The policies here are the
 * defaults; {@link PolicyStore} layers runtime overrides on top.
 *
 * @param keyPrefix      prefix for every Redis key the limiter writes
 * @param failOpen       when Redis is unreachable or slow: {@code true} lets traffic through
 *                       (availability over protection), {@code false} answers 503
 * @param redisTimeout   longest the gateway waits for Redis before applying {@code failOpen}
 * @param trustedProxies how many reverse proxies in front of the gateway append to
 *                       {@code X-Forwarded-For}; 0 means use the TCP peer address
 * @param configPoll     how often each instance re-reads overrides, as a backstop for missed
 *                       change notifications
 */
@ConfigurationProperties("gateway.rate-limit")
public record RateLimitProperties(
        @DefaultValue("rl") String keyPrefix,
        @DefaultValue("true") boolean failOpen,
        @DefaultValue("250ms") Duration redisTimeout,
        @DefaultValue("0") int trustedProxies,
        @DefaultValue("10s") Duration configPoll,
        Map<String, List<LimitRule>> policies) {

    public RateLimitProperties {
        policies = policies == null ? Map.of() : Map.copyOf(policies);
        policies.forEach(RateLimitProperties::validatePolicy);
        if (trustedProxies < 0) {
            throw new IllegalArgumentException("trusted-proxies must be >= 0");
        }
    }

    static void validatePolicy(String name, List<LimitRule> rules) {
        if (name == null || !name.matches("[a-z0-9][a-z0-9-]{0,39}")) {
            throw new IllegalArgumentException("Policy names are lower-case letters, digits and dashes: '" + name + "'");
        }
        if (rules == null || rules.isEmpty()) {
            throw new IllegalArgumentException("Rate-limit policy '" + name + "' has no limits");
        }
    }
}
