package com.gateway.ratelimit;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Rate-limit settings. A <em>policy</em> is a named list of buckets that a request must all
 * pass; a route picks one with {@code - RateLimit=<policy>}.
 *
 * @param keyPrefix      prefix for every Redis key the limiter writes
 * @param failOpen       when Redis is unreachable or slow: {@code true} lets traffic through
 *                       (availability over protection), {@code false} answers 503
 * @param redisTimeout   longest the gateway waits for Redis before applying {@code failOpen}
 * @param trustedProxies how many reverse proxies in front of the gateway append to
 *                       {@code X-Forwarded-For}; 0 means use the TCP peer address
 */
@ConfigurationProperties("gateway.rate-limit")
public record RateLimitProperties(
        @DefaultValue("rl") String keyPrefix,
        @DefaultValue("true") boolean failOpen,
        @DefaultValue("250ms") Duration redisTimeout,
        @DefaultValue("0") int trustedProxies,
        Map<String, List<BucketRule>> policies) {

    public RateLimitProperties {
        policies = policies == null ? Map.of() : Map.copyOf(policies);
        policies.forEach((name, rules) -> {
            if (rules == null || rules.isEmpty()) {
                throw new IllegalArgumentException("Rate-limit policy '" + name + "' has no buckets");
            }
        });
        if (trustedProxies < 0) {
            throw new IllegalArgumentException("trusted-proxies must be >= 0");
        }
    }

    public List<BucketRule> policy(String name) {
        List<BucketRule> rules = policies.get(name);
        if (rules == null) {
            throw new IllegalArgumentException(
                    "Unknown rate-limit policy '" + name + "'; defined: " + policies.keySet());
        }
        return rules;
    }

    /** Who a bucket is shared by. */
    public enum KeyType {
        /** Every request from one client address shares the bucket. */
        IP,
        /** Every request carrying the same credentials shares the bucket; anonymous ones fall back to IP. */
        CLIENT
    }

    /**
     * One token bucket: holds up to {@code capacity} tokens (the burst), refills continuously at
     * {@code refillPerSecond} (the sustained rate), and each request costs {@code cost} tokens.
     */
    public record BucketRule(KeyType key, long capacity, double refillPerSecond, @DefaultValue("1") long cost) {
        public BucketRule {
            if (key == null) {
                throw new IllegalArgumentException("bucket key is required (ip or client)");
            }
            if (capacity < 1) {
                throw new IllegalArgumentException("capacity must be >= 1");
            }
            if (!(refillPerSecond > 0) || Double.isInfinite(refillPerSecond)) {
                throw new IllegalArgumentException("refill-per-second must be a positive number");
            }
            if (cost < 1 || cost > capacity) {
                // A cost above capacity could never be paid: every request would be refused forever.
                throw new IllegalArgumentException("cost must be between 1 and capacity");
            }
        }
    }
}
