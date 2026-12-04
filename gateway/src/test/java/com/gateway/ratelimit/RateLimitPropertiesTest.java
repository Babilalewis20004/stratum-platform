package com.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gateway.ratelimit.RateLimitProperties.BucketRule;
import com.gateway.ratelimit.RateLimitProperties.KeyType;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RateLimitPropertiesTest {

    @Test
    void rejectsBucketsThatCouldNeverAllowARequest() {
        assertThatThrownBy(() -> new BucketRule(KeyType.IP, 5, 1, 6)).hasMessageContaining("cost");
        assertThatThrownBy(() -> new BucketRule(KeyType.IP, 0, 1, 1)).hasMessageContaining("capacity");
        assertThatThrownBy(() -> new BucketRule(KeyType.IP, 5, 0, 1)).hasMessageContaining("refill");
        assertThatThrownBy(() -> new BucketRule(KeyType.IP, 5, Double.NaN, 1)).hasMessageContaining("refill");
        assertThatThrownBy(() -> new BucketRule(null, 5, 1, 1)).hasMessageContaining("key");
    }

    @Test
    void anUnknownPolicyNameFailsLoudly() {
        var props = new RateLimitProperties("rl", true, Duration.ofMillis(250), 0,
                Map.of("default", List.of(new BucketRule(KeyType.IP, 5, 1, 1))));
        assertThatThrownBy(() -> props.policy("defualt")).hasMessageContaining("defualt");
    }

    @Test
    void aPolicyNeedsAtLeastOneBucket() {
        assertThatThrownBy(() -> new RateLimitProperties("rl", true, Duration.ofMillis(250), 0, Map.of("empty", List.of())))
                .hasMessageContaining("empty");
    }
}
