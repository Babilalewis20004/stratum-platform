package com.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.gateway.TestcontainersConfiguration;
import com.gateway.ratelimit.LimitRule.KeyType;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.json.JsonMapper;

/** Runtime overrides shared by two "gateway instances" (stores with separate connections). */
class PolicyStoreIntegrationTest {

    static final LimitRule DEFAULT = LimitRule.tokenBucket(KeyType.CLIENT, 30, 5);
    static final LimitRule TIGHT = LimitRule.slidingWindow(KeyType.CLIENT, 2, Duration.ofMinutes(1));

    static GenericContainer<?> redis = new GenericContainer<>(TestcontainersConfiguration.REDIS).withExposedPorts(6379);

    static {
        redis.start();
    }

    LettuceConnectionFactory poolA;
    LettuceConnectionFactory poolB;
    PolicyStore a;
    PolicyStore b;
    ReactiveStringRedisTemplate admin;

    @BeforeEach
    void start() {
        poolA = connect();
        poolB = connect();
        admin = new ReactiveStringRedisTemplate(poolA);
        admin.execute(c -> c.serverCommands().flushAll()).blockLast();
    }

    @AfterEach
    void stop() {
        if (a != null) a.stop();
        if (b != null) b.stop();
        poolA.destroy();
        poolB.destroy();
    }

    static LettuceConnectionFactory connect() {
        var factory = new LettuceConnectionFactory(redis.getHost(), redis.getMappedPort(6379));
        factory.afterPropertiesSet();
        factory.start();
        return factory;
    }

    PolicyStore store(LettuceConnectionFactory pool, Duration poll) {
        var props = new RateLimitProperties("rl", true, Duration.ofMillis(250), 0, poll, Map.of("default", List.of(DEFAULT)));
        var store = new PolicyStore(props, new ReactiveStringRedisTemplate(pool), JsonMapper.builder().build());
        store.start();
        return store;
    }

    @Test
    void anOverrideReachesOtherInstancesThroughPubSubWithoutWaitingForThePoll() throws InterruptedException {
        Duration noPolling = Duration.ofHours(1); // first poll at startup only
        a = store(poolA, noPolling);
        b = store(poolB, noPolling);
        Thread.sleep(300); // let both subscriptions register

        a.override("default", List.of(TIGHT)).block();
        assertThat(a.rules("default")).as("the writer applies it before returning").containsExactly(TIGHT);
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(b.rules("default")).containsExactly(TIGHT));
        assertThat(b.snapshot().get("default").overridden()).isTrue();

        b.reset("default").block();
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(a.rules("default")).containsExactly(DEFAULT));
    }

    @Test
    void pollingCatchesChangesWhoseNotificationWasMissed() {
        b = store(poolB, Duration.ofMillis(200));
        // Written straight to Redis with no notification, as if the message had been lost.
        admin.opsForHash().put("rl:cfg:policies", "default",
                "[{\"key\":\"client\",\"algorithm\":\"sliding-window\",\"capacity\":2,\"window\":\"PT1M\"}]").block();
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertThat(b.rules("default")).containsExactly(TIGHT));
    }

    @Test
    void aNewInstancePicksUpOverridesAlreadyInForce() {
        a = store(poolA, Duration.ofHours(1));
        a.override("default", List.of(TIGHT)).block();
        b = store(poolB, Duration.ofHours(1));
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(b.rules("default")).containsExactly(TIGHT));
    }

    @Test
    void aCorruptStoredOverrideIsIgnoredAndTheDefaultStays() {
        b = store(poolB, Duration.ofMillis(200));
        admin.opsForHash().put("rl:cfg:policies", "default", "[{\"key\":\"client\",\"capacity\":0}]").block();
        admin.opsForHash().put("rl:cfg:policies", "no-such-policy", "[]").block();
        b.reload().block();
        assertThat(b.rules("default")).containsExactly(DEFAULT);
        assertThat(b.snapshot()).containsOnlyKeys("default");
    }

    @Test
    void parseRejectsUnknownPoliciesFieldsAndInvalidLimits() {
        a = store(poolA, Duration.ofHours(1));
        assertThatThrownBy(() -> a.parse("nope", List.of())).hasMessageContaining("Unknown policy");
        assertThatThrownBy(() -> a.parse("default", List.of(Map.of("key", "client", "capacty", 5))))
                .hasMessageContaining("capacity is required");
        assertThatThrownBy(() -> a.parse("default", List.of(Map.of("key", "client", "capacity", 5, "refillPerSecond", 1, "burst", 9))))
                .as("unknown fields are errors, not silently ignored")
                .hasMessageContaining("burst");
        assertThatThrownBy(() -> a.parse("default", List.of(Map.of("key", "client", "capacity", 5, "cost", 9, "refillPerSecond", 1))))
                .hasMessageContaining("cost");
        assertThatThrownBy(() -> a.parse("default", List.of())).hasMessageContaining("no limits");
    }

    @Test
    void ifRedisIsUnreachableTheLastKnownOverridesStay() {
        a = store(poolA, Duration.ofMillis(100));
        a.override("default", List.of(TIGHT)).block();
        poolA.destroy(); // this instance loses Redis
        await().pollDelay(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2))
                .untilAsserted(() -> assertThat(a.rules("default")).containsExactly(TIGHT));
        poolA = connect(); // for @AfterEach
    }
}
