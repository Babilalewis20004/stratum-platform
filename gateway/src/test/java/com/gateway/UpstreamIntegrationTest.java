package com.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.gateway.ratelimit.LimitRule;
import com.gateway.ratelimit.LimitRule.KeyType;
import com.gateway.ratelimit.PolicyStore;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4JCircuitBreakerFactory;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The gateway's behaviour when the ledger is slow or failing, plus request IDs and the access
 * log. Timeouts are 300 ms here, and the breaker judges the last 4 calls and stays open for 1 s.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class UpstreamIntegrationTest {

    static final StubLedger ledger = new StubLedger();
    static final String UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.ledger-uri", ledger::uri);
        registry.add("management.server.port", () -> "0");
        registry.add("gateway.upstream.timeouts.default", () -> "300");
        registry.add("gateway.upstream.timeouts.money", () -> "300");
        registry.add("gateway.upstream.circuit-breaker.sliding-window", () -> "4");
        registry.add("gateway.upstream.circuit-breaker.minimum-calls", () -> "4");
        registry.add("gateway.upstream.circuit-breaker.open-for", () -> "1s");
        registry.add("gateway.upstream.circuit-breaker.half-open-calls", () -> "2");
    }

    @AfterAll
    static void stopLedger() {
        ledger.close();
    }

    @Value("${local.server.port}")
    int port;

    @Autowired
    ReactiveStringRedisTemplate redis;

    @Autowired
    ReactiveResilience4JCircuitBreakerFactory breakers;

    @Autowired
    PolicyStore policies;

    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void resetState() {
        redis.execute(c -> c.serverCommands().flushAll()).blockLast();
        policies.reload().block(); // forget any override a test left behind
        ledger.reset();
        // find(), not circuitBreaker(): the latter would create one with default settings.
        breakers.getCircuitBreakerRegistry().find("ledger").ifPresent(CircuitBreaker::reset);
    }

    CircuitBreaker.State breakerState() {
        return breakers.getCircuitBreakerRegistry().find("ledger").map(CircuitBreaker::getState).orElse(CircuitBreaker.State.CLOSED);
    }

    @Nested
    class Timeouts {

        @Test
        void aSlowReadIsCutOffWith504() throws Exception {
            ledger.slow(Duration.ofSeconds(2));
            long start = System.nanoTime();
            HttpResponse<String> res = get("/api/v1/accounts");
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;

            assertThat(res.statusCode()).isEqualTo(504);
            assertThat(elapsedMs).as("cut off near the 300 ms route timeout").isLessThan(1_500);
            assertThat(res.headers().firstValue("Content-Type")).hasValue("application/problem+json");
            assertThat(res.body())
                    .contains("\"type\":\"https://ledger.example/problems/upstream-timeout\"")
                    .contains("\"instance\":\"/api/v1/accounts\"")
                    .contains("did not respond in time.\"")
                    .doesNotContain("Idempotency-Key");
        }

        @Test
        void aSlowTransferSaysItMayHaveBeenAppliedAndHowToRetrySafely() throws Exception {
            ledger.slow(Duration.ofSeconds(2));
            HttpResponse<String> res = send(request("/api/v1/transfers")
                    .header("Authorization", "Bearer " + TestTokens.valid("op", "OPERATOR"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build());

            assertThat(res.statusCode()).isEqualTo(504);
            assertThat(res.body())
                    .contains("may still have been applied")
                    .contains("same Idempotency-Key")
                    .contains("\"instance\":\"/api/v1/transfers\"");
        }
    }

    @Nested
    class Breaker {

        @Test
        void aLedger500IsPassedThroughAndNeverTripsTheBreaker() throws Exception {
            ledger.respond(500);
            for (int i = 0; i < 8; i++) {
                HttpResponse<String> res = get("/api/v1/accounts");
                assertThat(res.statusCode()).isEqualTo(500);
                assertThat(res.body()).as("the ledger's own body").contains("stub-500");
            }
            assertThat(breakerState()).isEqualTo(CircuitBreaker.State.CLOSED);
        }

        @Test
        void repeatedOutagesOpenTheCircuitWhichThenShieldsTheLedgerAndRecovers() throws Exception {
            ledger.respond(503);
            for (int i = 0; i < 4; i++) {
                HttpResponse<String> res = get("/api/v1/accounts");
                assertThat(res.statusCode()).isEqualTo(503);
                assertThat(res.body()).contains("upstream-unavailable").contains("The ledger is unavailable");
            }
            assertThat(ledger.hits()).as("a 503 is never retried, even for a GET").isEqualTo(4);
            assertThat(breakerState()).isEqualTo(CircuitBreaker.State.OPEN);

            // Open: answered at once, and the ledger is left alone to recover.
            HttpResponse<String> shed = get("/api/v1/accounts");
            assertThat(shed.statusCode()).isEqualTo(503);
            assertThat(shed.headers().firstValue("Retry-After")).hasValue("1");
            assertThat(shed.body()).contains("paused briefly");
            assertThat(ledger.hits()).isEqualTo(4);

            // The ledger recovers; after open-for, trial calls go through and close the circuit.
            ledger.respond(200);
            await().atMost(Duration.ofSeconds(3))
                    .until(() -> breakerState() == CircuitBreaker.State.HALF_OPEN);
            assertThat(get("/api/v1/accounts").statusCode()).isEqualTo(200);
            assertThat(get("/api/v1/accounts").statusCode()).isEqualTo(200);
            assertThat(breakerState()).isEqualTo(CircuitBreaker.State.CLOSED);
        }

        @Test
        void rateLimitedRequestsNeverReachTheBreaker() throws Exception {
            // Two calls allowed, then 429s. If a 429 reached the breaker as a success, the 4-call
            // window would fill with 2 failures + 2 "successes" = 50% and open. It must hold
            // exactly the 2 real calls.
            policies.override("default", List.of(LimitRule.tokenBucket(KeyType.CLIENT, 2, 0.001))).block();
            ledger.respond(503);
            assertThat(get("/api/v1/accounts").statusCode()).isEqualTo(503);
            assertThat(get("/api/v1/accounts").statusCode()).isEqualTo(503);
            for (int i = 0; i < 10; i++) {
                assertThat(get("/api/v1/accounts").statusCode()).isEqualTo(429);
            }
            CircuitBreaker.Metrics metrics = breakers.getCircuitBreakerRegistry().find("ledger").orElseThrow().getMetrics();
            assertThat(metrics.getNumberOfBufferedCalls()).isEqualTo(2);
            assertThat(metrics.getNumberOfFailedCalls()).isEqualTo(2);
            assertThat(breakerState()).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThat(ledger.hits()).isEqualTo(2);
        }
    }

    @Nested
    class RequestIdsAndAccessLog {

        @Test
        void aRequestIdIsCreatedForwardedAndReturned() throws Exception {
            HttpResponse<String> res = get("/api/v1/accounts");
            String id = res.headers().firstValue("X-Request-Id").orElseThrow();
            assertThat(id).matches(UUID_PATTERN);
            assertThat(res.headers().allValues("X-Request-Id")).as("not duplicated by the ledger's echo").hasSize(1);
            assertThat(ledger.lastHeaders().get("X-Request-Id")).isEqualTo(id);
        }

        @Test
        void aWellFormedCallerIdIsKeptAndAMalformedOneReplaced() throws Exception {
            HttpResponse<String> kept = send(request("/api/v1/accounts").header("X-Request-Id", "client-trace.42").build());
            assertThat(kept.headers().firstValue("X-Request-Id")).hasValue("client-trace.42");
            assertThat(ledger.lastHeaders().get("X-Request-Id")).isEqualTo("client-trace.42");

            HttpResponse<String> replaced = send(request("/api/v1/accounts").header("X-Request-Id", "x".repeat(65)).build());
            assertThat(replaced.headers().firstValue("X-Request-Id").orElseThrow()).matches(UUID_PATTERN);
        }

        @Test
        void gatewayErrorsCarryTheRequestIdInHeaderAndBody() throws Exception {
            ledger.slow(Duration.ofSeconds(2));
            HttpResponse<String> res = get("/api/v1/accounts");
            String id = res.headers().firstValue("X-Request-Id").orElseThrow();
            assertThat(res.body()).contains("\"requestId\":\"" + id + "\"");
        }

        @Test
        void everyRequestGetsOneAccessLogLine(CapturedOutput output) throws Exception {
            String token = TestTokens.valid("op", "OPERATOR");
            HttpResponse<String> ok = send(request("/api/v1/accounts?cursor=secret-cursor")
                    .header("Authorization", "Bearer " + token).build());
            String id = ok.headers().firstValue("X-Request-Id").orElseThrow();

            String line = await().atMost(Duration.ofSeconds(2)).until(
                    () -> output.getOut().lines().filter(l -> l.contains("requestId=" + id)).findFirst().orElse(null),
                    l -> l != null);
            assertThat(line)
                    .contains("gateway.access")
                    .contains("method=GET path=/api/v1/accounts status=200")
                    .contains("route=ledger-api client=sub:op")
                    .contains("ratelimit=default:allowed upstream=-")
                    .doesNotContain("secret-cursor")
                    .doesNotContain(token);
            assertThat(output.getOut().lines().filter(l -> l.contains("requestId=" + id)).count()).isEqualTo(1);
        }

        @Test
        void theAccessLogNamesTheOriginalPathAndTheUpstreamOutcome(CapturedOutput output) throws Exception {
            ledger.slow(Duration.ofSeconds(2));
            String id = get("/api/v1/accounts").headers().firstValue("X-Request-Id").orElseThrow();
            String unrouted = get("/nowhere").headers().firstValue("X-Request-Id").orElseThrow();

            await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
                assertThat(output.getOut()).containsPattern(
                        "requestId=" + id + " method=GET path=/api/v1/accounts status=504 .* upstream=timeout");
                assertThat(output.getOut()).containsPattern(
                        "requestId=" + unrouted + " method=GET path=/nowhere status=404 durationMs=\\d+ route=- ");
            });
        }
    }

    // --- helpers -----------------------------------------------------------------------------

    HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(10));
    }

    HttpResponse<String> get(String path) throws Exception {
        return send(request(path).build());
    }

    HttpResponse<String> send(HttpRequest req) throws Exception {
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
