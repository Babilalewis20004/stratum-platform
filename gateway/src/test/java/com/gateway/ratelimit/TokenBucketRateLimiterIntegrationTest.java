package com.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import com.gateway.TestcontainersConfiguration;
import com.gateway.ratelimit.RateLimitProperties.BucketRule;
import com.gateway.ratelimit.RateLimitProperties.KeyType;
import com.gateway.ratelimit.TokenBucketRateLimiter.Bucket;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import reactor.core.publisher.Flux;

/**
 * The limiter against a real Redis. "Two gateway instances" are two limiters with separate
 * connection pools, which is all an instance is from Redis's point of view.
 */
class TokenBucketRateLimiterIntegrationTest {

    /** Refills so slowly that nothing comes back during a test. */
    private static final double NO_REFILL = 0.0001;

    static GenericContainer<?> redis = new GenericContainer<>(TestcontainersConfiguration.REDIS).withExposedPorts(6379);
    static LettuceConnectionFactory poolA;
    static LettuceConnectionFactory poolB;
    static TokenBucketRateLimiter instanceA;
    static TokenBucketRateLimiter instanceB;

    @BeforeAll
    static void start() {
        redis.start();
        poolA = connect();
        poolB = connect();
        instanceA = new TokenBucketRateLimiter(new ReactiveStringRedisTemplate(poolA));
        instanceB = new TokenBucketRateLimiter(new ReactiveStringRedisTemplate(poolB));
    }

    @AfterAll
    static void stop() {
        poolA.destroy();
        poolB.destroy();
        redis.stop();
    }

    private static LettuceConnectionFactory connect() {
        var factory = new LettuceConnectionFactory(redis.getHost(), redis.getMappedPort(6379));
        factory.afterPropertiesSet();
        factory.start();
        return factory;
    }

    private static Bucket bucket(long capacity, double refill) {
        return bucket(capacity, refill, 1);
    }

    private static Bucket bucket(long capacity, double refill, long cost) {
        return new Bucket("test:" + UUID.randomUUID(), new BucketRule(KeyType.CLIENT, capacity, refill, cost));
    }

    private static RateLimitDecision consume(Bucket... buckets) {
        return instanceA.tryConsume(List.of(buckets)).block(Duration.ofSeconds(5));
    }

    @Test
    void aFullBucketAllowsTheBurstThenRefuses() {
        Bucket b = bucket(5, NO_REFILL);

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
        Bucket b = bucket(2, 10); // one token every 100 ms
        assertThat(consume(b).allowed()).isTrue();
        assertThat(consume(b).allowed()).isTrue();

        RateLimitDecision refused = consume(b);
        assertThat(refused.allowed()).isFalse();
        assertThat(refused.retryAfterMillis()).isBetween(1L, 100L);

        Thread.sleep(refused.retryAfterMillis() + 30);
        assertThat(consume(b).allowed()).as("one token has refilled").isTrue();
        assertThat(consume(b).allowed()).as("but only one").isFalse();
    }

    @Test
    void retryAfterAccountsForTheCostOfTheRequest() {
        Bucket b = bucket(10, 1, 4); // 4 tokens a request, 1 token a second
        assertThat(consume(b).allowed()).isTrue();  // 6 left
        assertThat(consume(b).allowed()).isTrue();  // 2 left
        RateLimitDecision refused = consume(b);
        assertThat(refused.allowed()).isFalse();
        // needs 2 more tokens at 1/s: about 2 s (slightly less, as a little has refilled)
        assertThat(refused.retryAfterMillis()).isBetween(1_900L, 2_000L);
        assertThat(refused.resetMillis()).isBetween(7_900L, 8_000L);
    }

    @Test
    void aRefusalFromOneBucketChargesNoneOfTheOthers() {
        Bucket roomy = bucket(10, NO_REFILL);
        Bucket tight = bucket(1, NO_REFILL);

        assertThat(consume(roomy, tight).allowed()).isTrue();   // roomy 9, tight 0
        for (int i = 0; i < 5; i++) {
            assertThat(consume(roomy, tight).allowed()).isFalse();
        }
        // The five refusals cost roomy nothing: it still has 9, so this leaves 8.
        assertThat(consume(roomy).remaining()).isEqualTo(8);
    }

    @Test
    void headersDescribeTheTightestBucket() {
        Bucket roomy = bucket(100, NO_REFILL);
        Bucket tight = bucket(3, NO_REFILL);

        RateLimitDecision d = consume(roomy, tight);
        assertThat(d.limit()).isEqualTo(3);
        assertThat(d.remaining()).isEqualTo(2);
    }

    @Test
    void idleBucketsExpireOnceTheyWouldBeFullAgain() {
        Bucket b = bucket(10, 5); // empty → full takes 2 s
        consume(b);               // 9 left: full again in 200 ms
        Long ttl = new ReactiveStringRedisTemplate(poolA).getExpire(b.key()).map(Duration::toMillis).block();
        assertThat(ttl).isBetween(1L, 1_200L);
    }

    @Test
    void concurrentRequestsAcrossTwoGatewayInstancesNeverExceedTheLimit() {
        Bucket shared = bucket(50, NO_REFILL);
        TokenBucketRateLimiter[] instances = {instanceA, instanceB};

        long allowed = Flux.range(0, 400)
                .flatMap(i -> instances[i % 2].tryConsume(List.of(shared)), 64)
                .filter(RateLimitDecision::allowed)
                .count()
                .block(Duration.ofSeconds(30));

        assertThat(allowed).isEqualTo(50);
    }
}
