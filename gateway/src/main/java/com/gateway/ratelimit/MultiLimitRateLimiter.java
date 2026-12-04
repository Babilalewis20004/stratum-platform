package com.gateway.ratelimit;

import com.gateway.ratelimit.LimitRule.Algorithm;
import java.util.ArrayList;
import java.util.List;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * Distributed rate limiter: token buckets and sliding-window logs, checked together in one
 * atomic Lua call. All state lives in Redis, so any number of gateway instances enforce one
 * shared limit with no coordination between them, and concurrent requests can never both take
 * the last unit of allowance.
 */
@Component
public class MultiLimitRateLimiter {

    /** A limit to charge: its Redis key and the rule that sizes it. */
    public record Limit(String key, LimitRule rule) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static final RedisScript<List<Object>> SCRIPT =
            (RedisScript) RedisScript.of(new ClassPathResource("scripts/rate_limit.lua"), List.class);

    private final ReactiveStringRedisTemplate redis;

    public MultiLimitRateLimiter(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Charges every limit if all of them have room, otherwise none. */
    public Mono<RateLimitDecision> tryConsume(List<Limit> limits) {
        if (limits.isEmpty()) {
            throw new IllegalArgumentException("at least one limit is required");
        }
        List<String> keys = new ArrayList<>(limits.size());
        List<String> args = new ArrayList<>(limits.size() * 4);
        for (Limit l : limits) {
            LimitRule r = l.rule();
            keys.add(l.key());
            args.add(r.algorithm().code);
            args.add(Long.toString(r.capacity()));
            args.add(r.algorithm() == Algorithm.TOKEN_BUCKET
                    ? Double.toString(r.refillPerSecond())
                    : Long.toString(r.window().toNanos() / 1_000)); // microseconds, Redis's TIME unit
            args.add(Long.toString(r.cost()));
        }
        return redis.execute(SCRIPT, keys, args)
                .collectList()
                .map(raw -> decide(flatten(raw), limits));
    }

    /**
     * The headers describe the most restrictive limit: when allowed, the one with the fewest
     * requests left; when refused, the one that takes longest to recover.
     */
    static RateLimitDecision decide(List<Long> reply, List<Limit> limits) {
        if (reply.size() != 1 + 3 * limits.size()) {
            throw new IllegalStateException("Unexpected rate-limit script reply: " + reply);
        }
        boolean allowed = reply.get(0) == 1L;

        int pick = 0;
        long retryAfter = 0;
        for (int i = 0; i < limits.size(); i++) {
            long remaining = reply.get(1 + 3 * i);
            long retry = reply.get(2 + 3 * i);
            retryAfter = Math.max(retryAfter, retry);
            boolean tighter = allowed
                    ? remaining < reply.get(1 + 3 * pick)
                        || (remaining == reply.get(1 + 3 * pick) && limits.get(i).rule().capacity() < limits.get(pick).rule().capacity())
                    : retry > reply.get(2 + 3 * pick);
            if (tighter) {
                pick = i;
            }
        }
        return new RateLimitDecision(
                allowed,
                limits.get(pick).rule().capacity(),
                reply.get(1 + 3 * pick),
                reply.get(3 + 3 * pick),
                retryAfter);
    }

    /**
     * Normalizes the script's array reply. Depending on the driver, the reactive API emits it
     * either as one list or element by element.
     */
    private static List<Long> flatten(List<?> raw) {
        List<Long> out = new ArrayList<>();
        for (Object o : raw) {
            if (o instanceof List<?> inner) {
                for (Object e : inner) {
                    out.add(((Number) e).longValue());
                }
            } else {
                out.add(((Number) o).longValue());
            }
        }
        return out;
    }
}
