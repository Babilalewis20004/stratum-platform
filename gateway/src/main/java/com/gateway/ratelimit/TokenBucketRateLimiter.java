package com.gateway.ratelimit;

import com.gateway.ratelimit.RateLimitProperties.BucketRule;
import java.util.ArrayList;
import java.util.List;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * Distributed token bucket. All state lives in Redis and every check is one atomic Lua call,
 * so any number of gateway instances enforce one shared limit with no coordination between
 * them, and concurrent requests can never both spend the last token.
 */
@Component
public class TokenBucketRateLimiter {

    /** A bucket to charge: its Redis key and the rule that sizes it. */
    public record Bucket(String key, BucketRule rule) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static final RedisScript<List<Object>> SCRIPT =
            (RedisScript) RedisScript.of(new ClassPathResource("scripts/token_bucket.lua"), List.class);

    private final ReactiveStringRedisTemplate redis;

    public TokenBucketRateLimiter(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Charges every bucket if all of them can pay, otherwise none. */
    public Mono<RateLimitDecision> tryConsume(List<Bucket> buckets) {
        if (buckets.isEmpty()) {
            throw new IllegalArgumentException("at least one bucket is required");
        }
        List<String> keys = new ArrayList<>(buckets.size());
        List<String> args = new ArrayList<>(buckets.size() * 3);
        for (Bucket b : buckets) {
            keys.add(b.key());
            args.add(Long.toString(b.rule().capacity()));
            args.add(Double.toString(b.rule().refillPerSecond()));
            args.add(Long.toString(b.rule().cost()));
        }
        return redis.execute(SCRIPT, keys, args)
                .collectList()
                .map(raw -> decide(flatten(raw), buckets));
    }

    static RateLimitDecision decide(List<Long> reply, List<Bucket> buckets) {
        if (reply.size() != 1 + 3 * buckets.size()) {
            throw new IllegalStateException("Unexpected rate-limit script reply: " + reply);
        }
        boolean allowed = reply.get(0) == 1L;

        int pick = 0;
        long retryAfter = 0;
        for (int i = 0; i < buckets.size(); i++) {
            long remaining = reply.get(1 + 3 * i);
            long retry = reply.get(2 + 3 * i);
            retryAfter = Math.max(retryAfter, retry);
            if (allowed ? isTighter(remaining, buckets.get(i), reply.get(1 + 3 * pick), buckets.get(pick))
                        : retry > reply.get(2 + 3 * pick)) {
                pick = i;
            }
        }
        return new RateLimitDecision(
                allowed,
                buckets.get(pick).rule().capacity(),
                reply.get(1 + 3 * pick),
                reply.get(3 + 3 * pick),
                retryAfter);
    }

    private static boolean isTighter(long remaining, Bucket bucket, long bestRemaining, Bucket best) {
        return remaining < bestRemaining
                || (remaining == bestRemaining && bucket.rule().capacity() < best.rule().capacity());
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
