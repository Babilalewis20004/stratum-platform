package com.gateway.ratelimit;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The policies currently in force: the defaults from configuration, with any runtime
 * overrides layered on top.
 *
 * <p>Overrides live in Redis (hash {@code <prefix>:cfg:policies}, one JSON field per policy), so
 * every gateway instance sees the same ones. A change is announced on the channel
 * {@code <prefix>:cfg:changed}, and each instance reloads within milliseconds. Pub/sub is
 * fire-and-forget (a message sent while an instance is reconnecting is simply lost), so each
 * instance also re-reads every {@code configPoll} as a backstop.
 *
 * <p>If Redis is unreachable, the last overrides seen stay in force. Overrides are meant for
 * incident response, such as tightening a limit during an attack without a redeploy. A
 * permanent change belongs in {@code application.yml}, reviewed like any other code.
 */
@Component
public class PolicyStore implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(PolicyStore.class);
    private static final TypeReference<List<LimitRule>> RULES = new TypeReference<>() {};

    /** A policy as served: its limits and whether they come from an override. */
    public record EffectivePolicy(List<LimitRule> limits, boolean overridden) {}

    private final Map<String, List<LimitRule>> defaults;
    private final ReactiveStringRedisTemplate redis;
    private final JsonMapper json;
    private final RateLimitProperties props;
    private final String hashKey;
    private final String channel;

    private volatile Map<String, List<LimitRule>> overrides = Map.of();
    private final AtomicLong readsStarted = new AtomicLong();
    private long appliedRead;
    private volatile Disposable subscriptions;

    public PolicyStore(RateLimitProperties props, ReactiveStringRedisTemplate redis, JsonMapper json) {
        this.defaults = props.policies();
        this.redis = redis;
        this.props = props;
        // Strict reading: a typo in an override ("capacty") must be an error, not silently ignored.
        this.json = json.rebuild().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        this.hashKey = props.keyPrefix() + ":cfg:policies";
        this.channel = props.keyPrefix() + ":cfg:changed";
    }

    // --- reads (per request: in memory only) ----------------------------------------------

    public boolean exists(String policy) {
        return defaults.containsKey(policy);
    }

    /** Limits in force for a policy (never null for a configured policy). */
    public List<LimitRule> rules(String policy) {
        List<LimitRule> override = overrides.get(policy);
        return override != null ? override : defaults.get(policy);
    }

    public Map<String, EffectivePolicy> snapshot() {
        Map<String, List<LimitRule>> current = overrides;
        Map<String, EffectivePolicy> out = new TreeMap<>();
        defaults.forEach((name, rules) -> {
            List<LimitRule> override = current.get(name);
            out.put(name, new EffectivePolicy(override != null ? override : rules, override != null));
        });
        return out;
    }

    // --- writes (admin) ---------------------------------------------------------------------

    /** Parses and validates an override, without storing it. */
    public List<LimitRule> parse(String policy, Object limits) {
        if (!exists(policy)) {
            throw new IllegalArgumentException("Unknown policy '" + policy + "'; defined: " + defaults.keySet());
        }
        List<LimitRule> rules;
        try {
            rules = json.convertValue(limits, RULES);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(rootMessage(e), e);
        }
        RateLimitProperties.validatePolicy(policy, rules);
        if (rules.stream().anyMatch(r -> r == null)) {
            throw new IllegalArgumentException("limits must not contain null entries");
        }
        return List.copyOf(rules);
    }

    /** Stores an override for every instance and applies it here before completing. */
    public Mono<Void> override(String policy, List<LimitRule> rules) {
        String value = json.writeValueAsString(rules);
        return redis.opsForHash().put(hashKey, policy, value)
                .then(redis.convertAndSend(channel, policy))
                .then(reload());
    }

    /** Removes an override; the configured default applies again. */
    public Mono<Void> reset(String policy) {
        return redis.opsForHash().remove(hashKey, policy)
                .then(redis.convertAndSend(channel, policy))
                .then(reload());
    }

    // --- synchronisation ----------------------------------------------------------------------

    /**
     * Re-reads all overrides. Concurrent reloads can finish out of order, so a result is only
     * applied if no read that <em>started</em> later has been applied already. On a single
     * Redis node, a later read never sees older data, so the newest state always wins.
     */
    public Mono<Void> reload() {
        return Mono.defer(() -> {
            long read = readsStarted.incrementAndGet();
            return redis.<String, String>opsForHash().entries(hashKey)
                    .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                    .doOnNext(raw -> apply(read, raw))
                    .then();
        });
    }

    private synchronized void apply(long read, Map<String, String> raw) {
        if (read <= appliedRead) {
            return;
        }
        appliedRead = read;
        Map<String, List<LimitRule>> parsed = new HashMap<>();
        raw.forEach((policy, value) -> {
            if (!exists(policy)) {
                return; // e.g. written by a newer gateway version with more routes
            }
            try {
                parsed.put(policy, parse(policy, json.readTree(value)));
            } catch (RuntimeException e) {
                log.error("Ignoring invalid rate-limit override for '{}', default stays in force: {}", policy, e.getMessage());
            }
        });
        if (!parsed.equals(overrides)) {
            log.info("Rate-limit overrides now in force: {}", parsed.isEmpty() ? "none" : parsed.keySet());
        }
        overrides = Map.copyOf(parsed);
    }

    @Override
    public void start() {
        Retry forever = Retry.backoff(Long.MAX_VALUE, java.time.Duration.ofSeconds(1))
                .maxBackoff(java.time.Duration.ofSeconds(30));
        // defer(): listenToChannel connects as soon as it's called, and a gateway that may fail
        // open must still start while Redis is down. Errors go to retryWhen instead.
        Disposable notifications = Flux.defer(() -> redis.listenToChannel(channel))
                .concatMap(message -> reload().onErrorResume(e -> Mono.empty()))
                .retryWhen(forever)
                .subscribe();
        Disposable polling = Flux.interval(java.time.Duration.ZERO, props.configPoll())
                .onBackpressureDrop()
                .concatMap(tick -> reload().onErrorResume(e -> {
                    log.debug("Could not refresh rate-limit overrides (keeping current): {}", e.toString());
                    return Mono.empty();
                }))
                .subscribe();
        subscriptions = Disposables.composite(notifications, polling);
    }

    @Override
    public void stop() {
        Disposable s = subscriptions;
        if (s != null) {
            s.dispose();
            subscriptions = null;
        }
    }

    @Override
    public boolean isRunning() {
        return subscriptions != null;
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t.getMessage() != null ? t.getMessage() : e.toString();
    }
}
