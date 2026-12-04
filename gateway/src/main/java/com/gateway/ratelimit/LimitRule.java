package com.gateway.ratelimit;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import java.time.Duration;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * One limit within a policy.
 *
 * <ul>
 *   <li><b>token-bucket:</b> up to {@code capacity} requests in a burst, refilled continuously at
 *       {@code refillPerSecond}. Smooths traffic and tolerates short bursts.</li>
 *   <li><b>sliding-window:</b> at most {@code capacity} requests in <em>any</em> period of length
 *       {@code window}. A strict quota with no burst at window boundaries, which suits counting
 *       attempts (logins) or expensive operations.</li>
 * </ul>
 *
 * Fields are wrapper types so that a JSON override with a missing field reports a clear
 * validation message, not a Jackson primitive-null error.
 *
 * @param roles if non-empty, the rule applies only to callers with at least one of these roles.
 *              {@code UNVERIFIED} matches callers without a verified token
 *              (see {@link com.gateway.identity.Caller#UNVERIFIED}).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record LimitRule(
        KeyType key,
        Algorithm algorithm,
        Long capacity,
        Double refillPerSecond,
        Duration window,
        Long cost,
        Set<String> roles) {

    public LimitRule {
        if (key == null) {
            throw new IllegalArgumentException("key is required (ip, client or global)");
        }
        algorithm = algorithm == null ? Algorithm.TOKEN_BUCKET : algorithm;
        cost = cost == null ? 1L : cost;
        roles = roles == null ? Set.of()
                : Collections.unmodifiableSortedSet(new TreeSet<>(roles.stream().map(r -> r.strip().toUpperCase(Locale.ROOT)).toList()));
        if (capacity == null) {
            throw new IllegalArgumentException("capacity is required");
        }
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be >= 1");
        }
        if (cost < 1 || cost > capacity) {
            // A cost above capacity could never be paid: every request would be refused forever.
            throw new IllegalArgumentException("cost must be between 1 and capacity");
        }
        switch (algorithm) {
            case TOKEN_BUCKET -> {
                if (refillPerSecond == null || !(refillPerSecond > 0) || refillPerSecond.isInfinite()) {
                    throw new IllegalArgumentException("token-bucket needs a positive refill-per-second");
                }
                if (window != null) {
                    throw new IllegalArgumentException("window applies only to sliding-window");
                }
            }
            case SLIDING_WINDOW -> {
                if (window == null || window.toMillis() < 1 || window.compareTo(Duration.ofDays(1)) > 0) {
                    throw new IllegalArgumentException("sliding-window needs a window between 1ms and 1 day");
                }
                if (refillPerSecond != null) {
                    throw new IllegalArgumentException("refill-per-second applies only to token-bucket");
                }
                if (capacity > 10_000) {
                    // The window keeps one entry per request, so memory is O(capacity) per key.
                    throw new IllegalArgumentException("sliding-window capacity is capped at 10000; use a token bucket for larger limits");
                }
            }
        }
    }

    public static LimitRule tokenBucket(KeyType key, long capacity, double refillPerSecond) {
        return new LimitRule(key, Algorithm.TOKEN_BUCKET, capacity, refillPerSecond, null, null, null);
    }

    public static LimitRule slidingWindow(KeyType key, long capacity, Duration window) {
        return new LimitRule(key, Algorithm.SLIDING_WINDOW, capacity, null, window, null, null);
    }

    public LimitRule withCost(long newCost) {
        return new LimitRule(key, algorithm, capacity, refillPerSecond, window, newCost, roles);
    }

    public LimitRule forRoles(String... newRoles) {
        return new LimitRule(key, algorithm, capacity, refillPerSecond, window, cost, Set.of(newRoles));
    }

    /** Whether this rule applies to a caller holding {@code callerRoles}. */
    public boolean appliesTo(Set<String> callerRoles) {
        return roles.isEmpty() || roles.stream().anyMatch(callerRoles::contains);
    }

    /** Who a limit's counter is shared by. */
    public enum KeyType {
        /** All requests from one client address. */
        IP,
        /** One caller: the verified JWT subject, else a hash of the credentials, else the address. */
        CLIENT,
        /** Everyone together, to cap the total load on the upstream. */
        GLOBAL;

        @JsonCreator
        public static KeyType parse(String value) {
            return Enum.valueOf(KeyType.class, normalize(value));
        }

        @JsonValue
        public String json() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public enum Algorithm {
        TOKEN_BUCKET("tb"),
        SLIDING_WINDOW("sw");

        /** Code passed to the Lua script. */
        final String code;

        Algorithm(String code) {
            this.code = code;
        }

        @JsonCreator
        public static Algorithm parse(String value) {
            return Enum.valueOf(Algorithm.class, normalize(value));
        }

        @JsonValue
        public String json() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }
    }

    /** Accepts {@code sliding-window}, {@code SLIDING_WINDOW}, {@code slidingWindow}... alike. */
    private static String normalize(String value) {
        if (value == null) {
            throw new IllegalArgumentException("missing value");
        }
        return value.strip().replaceAll("([a-z])([A-Z])", "$1_$2").replace('-', '_').toUpperCase(Locale.ROOT);
    }
}
