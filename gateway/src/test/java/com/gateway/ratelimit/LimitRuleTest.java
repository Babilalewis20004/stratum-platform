package com.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gateway.ratelimit.LimitRule.Algorithm;
import com.gateway.ratelimit.LimitRule.KeyType;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

class LimitRuleTest {

    @Test
    void rejectsLimitsThatCouldNeverAllowARequest() {
        assertThatThrownBy(() -> LimitRule.tokenBucket(KeyType.IP, 5, 1).withCost(6)).hasMessageContaining("cost");
        assertThatThrownBy(() -> LimitRule.tokenBucket(KeyType.IP, 0, 1)).hasMessageContaining("capacity");
        assertThatThrownBy(() -> LimitRule.tokenBucket(KeyType.IP, 5, 0)).hasMessageContaining("refill");
        assertThatThrownBy(() -> LimitRule.tokenBucket(KeyType.IP, 5, Double.NaN)).hasMessageContaining("refill");
        assertThatThrownBy(() -> LimitRule.slidingWindow(KeyType.IP, 5, Duration.ZERO)).hasMessageContaining("window");
        assertThatThrownBy(() -> new LimitRule(null, null, 5L, 1.0, null, null, null)).hasMessageContaining("key");
    }

    @Test
    void rejectsSettingsMeantForTheOtherAlgorithm() {
        assertThatThrownBy(() -> new LimitRule(KeyType.IP, Algorithm.TOKEN_BUCKET, 5L, 1.0, Duration.ofMinutes(1), null, null))
                .hasMessageContaining("window applies only to sliding-window");
        assertThatThrownBy(() -> new LimitRule(KeyType.IP, Algorithm.SLIDING_WINDOW, 5L, 1.0, Duration.ofMinutes(1), null, null))
                .hasMessageContaining("refill-per-second applies only to token-bucket");
    }

    @Test
    void capsSlidingWindowsBecauseTheyStoreOneEntryPerRequest() {
        assertThatThrownBy(() -> LimitRule.slidingWindow(KeyType.IP, 10_001, Duration.ofMinutes(1)))
                .hasMessageContaining("10000");
    }

    @Test
    void defaultsToATokenBucketCostingOne() {
        LimitRule rule = new LimitRule(KeyType.IP, null, 5L, 1.0, null, null, null);
        assertThat(rule.algorithm()).isEqualTo(Algorithm.TOKEN_BUCKET);
        assertThat(rule.cost()).isEqualTo(1);
        assertThat(rule.appliesTo(Set.of("ANYONE"))).isTrue();
    }

    @Test
    void roleScopedRulesApplyOnlyToThoseRoles() {
        LimitRule rule = LimitRule.tokenBucket(KeyType.CLIENT, 5, 1).forRoles("auditor");
        assertThat(rule.roles()).containsExactly("AUDITOR");
        assertThat(rule.appliesTo(Set.of("AUDITOR", "OPERATOR"))).isTrue();
        assertThat(rule.appliesTo(Set.of("OPERATOR"))).isFalse();
        assertThat(rule.appliesTo(Set.of("UNVERIFIED"))).isFalse();
    }

    @Test
    void roundTripsThroughJsonAndAcceptsLenientEnumSpellings() {
        JsonMapper json = JsonMapper.builder().build();
        String input = """
                [{"key":"Client","algorithm":"SLIDING_WINDOW","capacity":5,"window":"PT1M","roles":["auditor"]},
                 {"key":"ip","algorithm":"tokenBucket","capacity":10,"refillPerSecond":2.5}]
                """;
        List<LimitRule> rules = json.readValue(input, new TypeReference<>() {});
        assertThat(rules).containsExactly(
                LimitRule.slidingWindow(KeyType.CLIENT, 5, Duration.ofMinutes(1)).forRoles("AUDITOR"),
                LimitRule.tokenBucket(KeyType.IP, 10, 2.5));

        String written = json.writeValueAsString(rules);
        assertThat(written).contains("\"key\":\"client\"").contains("\"algorithm\":\"sliding-window\"");
        assertThat(json.<List<LimitRule>>readValue(written, new TypeReference<>() {})).isEqualTo(rules);
    }

    @Test
    void policyNamesAndContentsAreValidated() {
        assertThatThrownBy(() -> RateLimitProperties.validatePolicy("Bad Name", List.of(LimitRule.tokenBucket(KeyType.IP, 1, 1))))
                .hasMessageContaining("Policy names");
        assertThatThrownBy(() -> RateLimitProperties.validatePolicy("empty", List.of())).hasMessageContaining("empty");
    }
}
