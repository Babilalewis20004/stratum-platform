package com.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** What the gateway does when Redis is down, in each failure mode. No Redis is started here. */
class RedisOutageIntegrationTest {

    static final StubLedger ledger = new StubLedger();

    @AfterAll
    static void stopLedger() {
        ledger.close();
    }

    static void common(DynamicPropertyRegistry registry) {
        registry.add("gateway.ledger-uri", ledger::uri);
        registry.add("management.server.port", () -> "0");
        registry.add("spring.data.redis.port", RedisOutageIntegrationTest::closedPort);
    }

    /** A port that was free a moment ago, so connecting to it is refused straight away. */
    static int closedPort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static HttpResponse<String> get(int port) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/accounts")).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    class FailOpen {
        @DynamicPropertySource
        static void properties(DynamicPropertyRegistry registry) {
            common(registry);
            registry.add("gateway.rate-limit.fail-open", () -> "true");
        }

        @Value("${local.server.port}")
        int port;

        @Test
        void trafficFlowsUnlimitedAndWithoutRateLimitHeaders() throws Exception {
            HttpResponse<String> res = get(port);
            assertThat(res.statusCode()).isEqualTo(200);
            assertThat(res.headers().firstValue("RateLimit-Limit")).isEmpty();
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    class FailClosed {
        @DynamicPropertySource
        static void properties(DynamicPropertyRegistry registry) {
            common(registry);
            registry.add("gateway.rate-limit.fail-open", () -> "false");
        }

        @Value("${local.server.port}")
        int port;

        @Test
        void requestsAreRefusedWith503AndNeverReachTheLedger() throws Exception {
            int before = ledger.hits();
            HttpResponse<String> res = get(port);
            assertThat(res.statusCode()).isEqualTo(503);
            assertThat(res.headers().firstValue("Retry-After")).hasValue("1");
            assertThat(res.body()).contains("rate-limiter-unavailable");
            assertThat(ledger.hits()).isEqualTo(before);
        }
    }
}
