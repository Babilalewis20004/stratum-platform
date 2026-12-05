package com.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.gateway.ratelimit.PolicyStore;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The Prometheus scrape on the management port, after real traffic through the gateway. The
 * {@code default} policy is shrunk to 3 per client so a few requests reach the limit.
 * {@code @AutoConfigureMetrics}: Spring Boot tests switch metrics exporters off unless asked.
 */
@AutoConfigureMetrics
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MetricsIntegrationTest {

    static final StubLedger ledger = new StubLedger();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.ledger-uri", ledger::uri);
        registry.add("management.server.port", () -> "0");
        String p = "gateway.rate-limit.policies.default";
        registry.add(p + "[0].key", () -> "client");
        registry.add(p + "[0].capacity", () -> "3");
        registry.add(p + "[0].refill-per-second", () -> "0.001");
    }

    @AfterAll
    static void stopLedger() {
        ledger.close();
    }

    @Value("${local.server.port}")
    int port;

    @Value("${local.management.port}")
    int managementPort;

    @Autowired
    ReactiveStringRedisTemplate redis;

    @Autowired
    PolicyStore policies;

    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void resetState() {
        redis.execute(c -> c.serverCommands().flushAll()).blockLast();
        policies.reload().block();
        ledger.reset();
    }

    @Test
    void countsAllowedAndLimitedDecisionsPerPolicy() throws Exception {
        double allowedBefore = sample("gateway_ratelimit_decisions_total", "outcome=\"allowed\",policy=\"default\"");
        double limitedBefore = sample("gateway_ratelimit_decisions_total", "outcome=\"limited\",policy=\"default\"");

        for (int i = 0; i < 5; i++) {
            get("/api/v1/accounts", "carol");
        }

        assertThat(sample("gateway_ratelimit_decisions_total", "outcome=\"allowed\",policy=\"default\""))
                .isEqualTo(allowedBefore + 3);
        assertThat(sample("gateway_ratelimit_decisions_total", "outcome=\"limited\",policy=\"default\""))
                .isEqualTo(limitedBefore + 2);
    }

    @Test
    void timesTheRedisCheckAsAHistogram() throws Exception {
        get("/api/v1/accounts", "dave");

        String scrape = scrape();
        assertThat(scrape).containsPattern("gateway_ratelimit_check_seconds_bucket\\{[^}]*le=\"0\\.00");
        assertThat(sample("gateway_ratelimit_check_seconds_count", "policy=\"default\",result=\"ok\"")).isPositive();
    }

    @Test
    void timesEveryRouteIncludingResponsesTheGatewayGaveItself() throws Exception {
        for (int i = 0; i < 4; i++) {
            get("/api/v1/accounts", "erin"); // the fourth is a 429 from the gateway
        }

        String scrape = scrape();
        assertThat(scrape).containsPattern("spring_cloud_gateway_requests_seconds_count\\{[^}]*routeId=\"ledger-api\"[^}]*status=\"OK\"");
        assertThat(scrape).containsPattern("spring_cloud_gateway_requests_seconds_count\\{[^}]*routeId=\"ledger-api\"[^}]*status=\"TOO_MANY_REQUESTS\"");
        assertThat(scrape).contains("spring_cloud_gateway_requests_seconds_bucket{");
    }

    @Test
    void exposesTheBreakerStateAndCountsFallbacksByReason() throws Exception {
        ledger.respond(503);
        double before = sample("gateway_upstream_fallbacks_total", "outcome=\"upstream-503\"");

        HttpResponse<String> res = get("/api/v1/accounts", "frank");

        assertThat(res.statusCode()).isEqualTo(503);
        assertThat(sample("gateway_upstream_fallbacks_total", "outcome=\"upstream-503\"")).isEqualTo(before + 1);
        String scrape = scrape();
        assertThat(scrape).containsPattern("resilience4j_circuitbreaker_state\\{[^}]*name=\"ledger\"[^}]*state=\"closed\"[^}]*} 1\\.0");
        assertThat(scrape).containsPattern("resilience4j_circuitbreaker_calls_seconds_count\\{[^}]*kind=\"failed\"[^}]*name=\"ledger\"");
    }

    @Test
    void metricsAreOnTheManagementPortOnly() throws Exception {
        HttpResponse<String> publicPort = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/prometheus")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(publicPort.statusCode()).isEqualTo(404);
        assertThat(scrape()).contains("application=\"gateway\"");
    }

    private HttpResponse<String> get(String path, String user) throws Exception {
        String basic = Base64.getEncoder().encodeToString((user + ":pw").getBytes(StandardCharsets.UTF_8));
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                        .header("Authorization", "Basic " + basic)
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private String scrape() throws Exception {
        HttpResponse<String> res = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/actuator/prometheus")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).isEqualTo(200);
        return res.body();
    }

    /** The value of the series whose labels include {@code labels} (in Prometheus's sorted order), or 0. */
    private double sample(String metric, String labels) throws Exception {
        Matcher m = Pattern.compile("(?m)^" + metric + "\\{[^}]*" + Pattern.quote(labels) + "[^}]*} (\\S+)$")
                .matcher(scrape());
        return m.find() ? Double.parseDouble(m.group(1)) : 0;
    }
}
