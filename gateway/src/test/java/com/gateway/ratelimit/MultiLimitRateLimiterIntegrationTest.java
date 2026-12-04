package com.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import com.gateway.TestcontainersConfiguration;
import com.gateway.ratelimit.LimitRule.KeyType;
import com.gateway.ratelimit.MultiLimitRateLimiter.Limit;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import reactor.core.publisher.Flux;

/**
 * The limiter against a real Redis. "Two gateway instances" are two limiters with separate
 * connection pools, which is all an instance is from Redis's point of view.
 */
class MultiLimitRateLimiterIntegrationTest {

    /** Refills so slowly that nothing comes back during a test. */
    static final double NO_REFILL = 0.0001;
    static final Duration LONG = Duration.ofHours(1);

    static GenericContainer<?> redis = new GenericContainer<>(TestcontainersConfiguration.REDIS).withExposedPorts(6379);
    static LettuceConnectionFactory poolA;
    static LettuceConnectionFactory poolB;
    static MultiLimitRateLimiter instanceA;
    static MultiLimitRateLimiter instanceB;

    @BeforeAll
    static void start() {
        redis.start();
        poolA = connect();
        poolB = connect();
        instanceA = new MultiLimitRateLimiter(new ReactiveStringRedisTemplate(poolA));
        instanceB = new MultiLimitRateLimiter(new ReactiveStringRedisTemplate(poolB));
    }

    @AfterAll
    static void stop() {
        poolA.destroy();
        poolB.destroy();
        redis.stop();
    }

    static LettuceConnectionFactory connect() {
        var factory = new LettuceConnectionFactory(redis.getHost(), redis.getMappedPort(6379));
        factory.afterPropertiesSet();
        factory.start();
        return factory;
    }

    static Limit limit(LimitRule rule) {
        return new Limit("test:" + UUID.randomUUID(), rule);
    }

    static Limit bucket(long capacity, double refill) {
        return limit(LimitRule.tokenBucket(KeyType.CLIENT, capacity, refill));
    }

    static Limit window(long capacity, Duration window) {
        return limit(LimitRule.slidingWindow(KeyType.CLIENT, capacity, window));
    }

    static RateLimitDecision consume(Limit... limits) {
        return instanceA.tryConsume(List.of(limits)).block(Duration.ofSeconds(5));
    }

    static Long ttlMillis(Limit l) {
        return new ReactiveStringRedisTemplate(poolA).getExpire(l.key()).map(Duration::toMillis).block();
    }

    static long allowedOutOf(int requests, Limit shared) {
        MultiLimitRateLimiter[] instances = {instanceA, instanceB};
        return Flux.range(0, requests)
                .flatMap(i -> instances[i % 2].tryConsume(List.of(shared)), 64)
                .filter(RateLimitDecision::allowed)
                .count()
                .block(Duration.ofSeconds(30));
    }

    @Nested
    class TokenBucket {

        @Test
        void aFullBucketAllowsTheBurstThenRefuses() {
            Limit b = bucket(5, NO_REFILL);
            for (int expectedRemaining = 4; expectedRemaining >= 0; expectedRemaining--) {
                RateLimitDecision d = consume(b);
                assertThat(d.allowed()).isTrue();
                assertThat(d.limit()).isEqualTo(5);
                assertThat(d.remaining()).isEqualTo(expectedRemaining);
            }
            RateLimitDecision refused = consume(b);
            assertThat(refused.allowed()).isFalse();
            assertThat(refused.remaining()).isZero();
            assertThat(refused.retryAfterMillis()).isPositive();
        }

        @Test
        void tokensRefillContinuouslyAtTheConfiguredRate() throws InterruptedException {
            // One token every 500 ms. Generous margins: on Windows, sleep() overshoots by up to
            // ~15 ms and a Docker round trip can add more, and "but only one" must still hold.
            Limit b = bucket(2, 2);
            assertThat(consume(b).allowed()).isTrue();
            assertThat(consume(b).allowed()).isTrue();

            RateLimitDecision refused = consume(b);
            assertThat(refused.allowed()).isFalse();
            assertThat(refused.retryAfterMillis()).isBetween(400L, 500L);

            Thread.sleep(refused.retryAfterMillis() + 100);
            assertThat(consume(b).allowed()).as("one token has refilled").isTrue();
            assertThat(consume(b).allowed()).as("but only one").isFalse();
        }

        @Test
        void retryAfterAccountsForTheCostOfTheRequest() {
            Limit b = limit(LimitRule.tokenBucket(KeyType.CLIENT, 10, 1).withCost(4)); // 4 a request, 1 token/s
            assertThat(consume(b).allowed()).isTrue();  // 6 left
            assertThat(consume(b).allowed()).isTrue();  // 2 left
            RateLimitDecision refused = consume(b);
            assertThat(refused.allowed()).isFalse();
            // needs 2 more tokens at 1/s: about 2 s (slightly less, as a little has refilled)
            assertThat(refused.retryAfterMillis()).isBetween(1_900L, 2_000L);
            assertThat(refused.resetMillis()).isBetween(7_900L, 8_000L);
        }

        @Test
        void idleBucketsExpireOnceTheyWouldBeFullAgain() {
            Limit b = bucket(10, 5); // empty → full takes 2 s
            consume(b);              // 9 left: full again in 200 ms
            assertThat(ttlMillis(b)).isBetween(1L, 1_200L);
        }

        @Test
        void aLoweredCapacityAppliesImmediately() {
            Limit big = bucket(10, NO_REFILL);
            consume(big); // 9 tokens stored
            Limit small = new Limit(big.key(), LimitRule.tokenBucket(KeyType.CLIENT, 3, NO_REFILL));
            assertThat(consume(small).remaining()).isEqualTo(2); // clamped to 3, then charged
        }

        @Test
        void concurrentRequestsAcrossTwoGatewayInstancesNeverExceedTheLimit() {
            assertThat(allowedOutOf(400, bucket(50, NO_REFILL))).isEqualTo(50);
        }
    }

    @Nested
    class SlidingWindow {

        @Test
        void allowsExactlyCapacityPerWindow() {
            Limit w = window(3, LONG);
            for (int expectedRemaining = 2; expectedRemaining >= 0; expectedRemaining--) {
                RateLimitDecision d = consume(w);
                assertThat(d.allowed()).isTrue();
                assertThat(d.remaining()).isEqualTo(expectedRemaining);
            }
            RateLimitDecision refused = consume(w);
            assertThat(refused.allowed()).isFalse();
            assertThat(refused.limit()).isEqualTo(3);
            // the oldest entry leaves the window in about an hour
            assertThat(refused.retryAfterMillis()).isBetween(LONG.toMillis() - 5_000, LONG.toMillis());
        }

        @Test
        void hasNoBurstAtTheWindowBoundary() throws InterruptedException {
            // A fixed window resets at the boundary, so a client can fit 2 × capacity into a
            // short span straddling it. A sliding window counts the last <window> from now, so
            // capacity is a hard ceiling for every span of that length.
            Duration span = Duration.ofMillis(600);
            Limit w = window(4, span);

            for (int i = 0; i < 4; i++) {
                assertThat(consume(w).allowed()).isTrue();
            }
            Thread.sleep(400); // a fixed window of 600 ms might well have rolled over by now
            assertThat(consume(w).allowed()).as("still within 600 ms of the first four").isFalse();

            Thread.sleep(250); // now > 600 ms since the first four
            for (int i = 0; i < 4; i++) {
                assertThat(consume(w).allowed()).as("the first four have slid out").isTrue();
            }
            assertThat(consume(w).allowed()).isFalse();
        }

        @Test
        void retryAfterIsWhenEnoughOldEntriesHaveLeftTheWindow() throws InterruptedException {
            Limit w = window(3, Duration.ofSeconds(2));
            consume(w);
            Thread.sleep(500);
            consume(w);
            consume(w);
            RateLimitDecision refused = consume(w);
            // the first entry, 500 ms old, leaves the 2 s window in about 1.5 s
            assertThat(refused.retryAfterMillis()).isBetween(1_400L, 1_500L);
            // the window is empty once the newest entry leaves: about 2 s
            assertThat(refused.resetMillis()).isBetween(1_900L, 2_000L);
        }

        @Test
        void aRequestCostingSeveralUnitsNeedsThatMuchRoom() {
            Limit w = limit(LimitRule.slidingWindow(KeyType.CLIENT, 5, LONG).withCost(2));
            assertThat(consume(w).remaining()).isEqualTo(3);
            assertThat(consume(w).remaining()).isEqualTo(1);
            assertThat(consume(w).allowed()).as("1 unit left, 2 needed").isFalse();
        }

        @Test
        void keysExpireWithTheirNewestEntry() {
            Limit w = window(10, Duration.ofSeconds(3));
            consume(w);
            assertThat(ttlMillis(w)).isBetween(3_000L, 4_000L);
        }

        @Test
        void concurrentRequestsAcrossTwoGatewayInstancesNeverExceedTheLimit() {
            // Also proves entries are unique: hundreds of requests land in the same microsecond
            // on Redis's clock, and a collision would let more than 50 through.
            Limit shared = window(50, LONG);
            assertThat(allowedOutOf(400, shared)).isEqualTo(50);
            assertThat(new ReactiveStringRedisTemplate(poolA).opsForZSet().size(shared.key()).block()).isEqualTo(50);
        }
    }

    @Nested
    class SeveralLimits {

        @Test
        void aRefusalFromOneLimitChargesNoneOfTheOthers() {
            Limit roomy = bucket(10, NO_REFILL);
            Limit roomyWindow = window(10, LONG);
            Limit tight = window(1, LONG);

            assertThat(consume(roomy, roomyWindow, tight).allowed()).isTrue(); // 9, 9, 0
            for (int i = 0; i < 5; i++) {
                assertThat(consume(roomy, roomyWindow, tight).allowed()).isFalse();
            }
            // The five refusals cost the others nothing.
            assertThat(consume(roomy).remaining()).isEqualTo(8);
            assertThat(consume(roomyWindow).remaining()).isEqualTo(8);
        }

        @Test
        void headersDescribeTheTightestLimit() {
            RateLimitDecision d = consume(bucket(100, NO_REFILL), window(3, LONG));
            assertThat(d.limit()).isEqualTo(3);
            assertThat(d.remaining()).isEqualTo(2);
        }

        @Test
        void whenRefusedRetryAfterWaitsForTheSlowestLimit() throws InterruptedException {
            Limit fastBucket = bucket(1, 10);            // back in 100 ms
            Limit slowWindow = window(1, Duration.ofSeconds(30));
            consume(fastBucket, slowWindow);
            RateLimitDecision refused = consume(fastBucket, slowWindow);
            assertThat(refused.retryAfterMillis()).isBetween(29_000L, 30_000L);
        }
    }
}
