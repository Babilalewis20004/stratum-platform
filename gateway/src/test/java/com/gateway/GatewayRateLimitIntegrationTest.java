package com.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The whole gateway (real Redis, stub ledger) over HTTP. Policy for these tests: 5 requests per
 * IP and 3 per credential, with refill too slow to matter.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayRateLimitIntegrationTest {

    static final StubLedger ledger = new StubLedger();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.ledger-uri", ledger::uri);
        registry.add("management.server.port", () -> "0");
        registry.add("gateway.rate-limit.policies.default[0].key", () -> "ip");
        registry.add("gateway.rate-limit.policies.default[0].capacity", () -> "5");
        registry.add("gateway.rate-limit.policies.default[0].refill-per-second", () -> "0.001");
        registry.add("gateway.rate-limit.policies.default[1].key", () -> "client");
        registry.add("gateway.rate-limit.policies.default[1].capacity", () -> "3");
        registry.add("gateway.rate-limit.policies.default[1].refill-per-second", () -> "0.001");
    }

    @AfterAll
    static void stopLedger() {
        ledger.close();
    }

    @Value("${local.server.port}")
    int port;

    @Autowired
    ReactiveStringRedisTemplate redis;

    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void resetState() {
        redis.execute(c -> c.serverCommands().flushAll()).blockLast();
        ledger.reset();
    }

    @Test
    void forwardsToTheLedgerAndReportsTheRemainingAllowance() throws Exception {
        HttpResponse<String> res = get("/api/v1/accounts?limit=5", basic("alice"));

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.body()).contains("\"upstream\":\"ledger\"").contains("/api/v1/accounts?limit=5");
        assertThat(res.headers().firstValue("RateLimit-Limit")).hasValue("3");
        assertThat(res.headers().firstValue("RateLimit-Remaining")).hasValue("2");
        assertThat(res.headers().firstValue("RateLimit-Reset")).isPresent();
        assertThat(ledger.hits()).isEqualTo(1);
    }

    @Test
    void overTheLimitAnswers429WithRetryAfterAndNeverReachesTheLedger() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertThat(get("/api/v1/accounts", basic("alice")).statusCode()).isEqualTo(200);
        }

        HttpResponse<String> refused = get("/api/v1/accounts", basic("alice"));

        assertThat(refused.statusCode()).isEqualTo(429);
        assertThat(refused.headers().firstValue("Retry-After")).isPresent();
        assertThat(Long.parseLong(refused.headers().firstValue("Retry-After").orElseThrow())).isPositive();
        assertThat(refused.headers().firstValue("RateLimit-Remaining")).hasValue("0");
        assertThat(refused.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(refused.body())
                .contains("\"type\":\"https://ledger.example/problems/rate-limited\"")
                .contains("\"status\":429")
                .contains("\"instance\":\"/api/v1/accounts\"");
        assertThat(ledger.hits()).as("the refused request was absorbed by the gateway").isEqualTo(3);
    }

    @Test
    void eachCredentialHasItsOwnBucket() throws Exception {
        for (int i = 0; i < 3; i++) {
            get("/api/v1/accounts", basic("alice"));
        }
        assertThat(get("/api/v1/accounts", basic("alice")).statusCode()).isEqualTo(429);
        assertThat(get("/api/v1/accounts", basic("bob")).statusCode()).isEqualTo(200);
    }

    @Test
    void sameUserWithAWrongPasswordCannotDrainTheRealUsersBucket() throws Exception {
        for (int i = 0; i < 3; i++) {
            get("/api/v1/accounts", "Basic " + b64("alice:guess-" + i));
        }
        // Three guesses, three different credentials: Alice's real credential is untouched.
        HttpResponse<String> res = get("/api/v1/accounts", basic("alice"));
        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("RateLimit-Remaining")).hasValue("1"); // IP bucket: 5 - 4
    }

    @Test
    void rotatingCredentialsOrSpoofingXForwardedForStillHitsThePerIpLimit() throws Exception {
        for (int i = 0; i < 5; i++) {
            HttpResponse<String> res = send(request("/api/v1/accounts")
                    .header("Authorization", "Basic " + b64("bot" + i + ":x"))
                    .header("X-Forwarded-For", "203.0.113." + i)
                    .build());
            assertThat(res.statusCode()).isEqualTo(200);
        }
        HttpResponse<String> res = send(request("/api/v1/accounts")
                .header("Authorization", "Basic " + b64("bot-new:x"))
                .header("X-Forwarded-For", "198.51.100.7")
                .build());
        assertThat(res.statusCode()).isEqualTo(429);
        assertThat(ledger.hits()).isEqualTo(5);
    }

    @Test
    void anonymousRequestsAreLimitedByAddress() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertThat(get("/api/v1/auth/token", null).statusCode()).isEqualTo(200);
        }
        assertThat(get("/api/v1/auth/token", null).statusCode()).isEqualTo(429);
    }

    @Test
    void apiDocsAreNotRateLimited() throws Exception {
        for (int i = 0; i < 10; i++) {
            HttpResponse<String> res = get("/v3/api-docs", null);
            assertThat(res.statusCode()).isEqualTo(200);
            assertThat(res.headers().firstValue("RateLimit-Limit")).isEmpty();
        }
    }

    @Test
    void pathsOutsideTheRoutesAre404AndNeverProxied() throws Exception {
        assertThat(get("/internal/admin", null).statusCode()).isEqualTo(404);
        assertThat(ledger.hits()).isZero();
    }

    // --- helpers -----------------------------------------------------------------------------

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpResponse<String> get(String path, String authorization) throws Exception {
        HttpRequest.Builder b = request(path);
        if (authorization != null) {
            b.header("Authorization", authorization);
        }
        return send(b.build());
    }

    private HttpResponse<String> send(HttpRequest req) throws Exception {
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static String basic(String user) {
        return "Basic " + b64(user + ":" + user);
    }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }
}
