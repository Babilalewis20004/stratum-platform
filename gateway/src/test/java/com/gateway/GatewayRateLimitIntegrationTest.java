package com.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.gateway.ratelimit.PolicyStore;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The whole gateway (real Redis, stub ledger) over HTTP. The {@code default} policy is
 * shrunk for these tests: 5 per IP, 3 per client, 4 per client for auditors, with refill too
 * slow to matter. The other policies are the real ones from application.yml.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayRateLimitIntegrationTest {

    static final StubLedger ledger = new StubLedger();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("gateway.ledger-uri", ledger::uri);
        registry.add("management.server.port", () -> "0");
        String p = "gateway.rate-limit.policies.default";
        registry.add(p + "[0].key", () -> "ip");
        registry.add(p + "[0].capacity", () -> "5");
        registry.add(p + "[0].refill-per-second", () -> "0.001");
        registry.add(p + "[1].key", () -> "client");
        registry.add(p + "[1].capacity", () -> "3");
        registry.add(p + "[1].refill-per-second", () -> "0.001");
        registry.add(p + "[1].roles", () -> "UNVERIFIED,OPERATOR,RECONCILER");
        registry.add(p + "[2].key", () -> "client");
        registry.add(p + "[2].capacity", () -> "4");
        registry.add(p + "[2].refill-per-second", () -> "0.001");
        registry.add(p + "[2].roles", () -> "AUDITOR");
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
        policies.reload().block(); // forget any override a test left behind
        ledger.reset();
    }

    @Nested
    class Limiting {

        @Test
        void forwardsToTheLedgerAndReportsTheRemainingAllowance() throws Exception {
            HttpResponse<String> res = get("/api/v1/accounts?limit=5", basic("alice"));

            assertThat(res.statusCode()).isEqualTo(200);
            assertThat(res.body()).contains("\"upstream\":\"ledger\"").contains("/api/v1/accounts?limit=5");
            assertThat(res.headers().firstValue("Gateway-RateLimit-Policy")).hasValue("default");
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
                assertThat(get("/api/v1/accounts", null).statusCode()).isEqualTo(200);
            }
            assertThat(get("/api/v1/accounts", null).statusCode()).isEqualTo(429);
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
    }

    @Nested
    class VerifiedIdentity {

        @Test
        void mintingMoreTokensDoesNotBuyMoreAllowance() throws Exception {
            // Each request uses a brand-new token for the same user, as if they logged in again.
            for (int i = 0; i < 3; i++) {
                assertThat(get("/api/v1/accounts", bearer(TestTokens.valid("op", "OPERATOR"))).statusCode()).isEqualTo(200);
            }
            assertThat(get("/api/v1/accounts", bearer(TestTokens.valid("op", "OPERATOR"))).statusCode()).isEqualTo(429);
            assertThat(get("/api/v1/accounts", bearer(TestTokens.valid("op2", "OPERATOR"))).statusCode()).isEqualTo(200);
        }

        @Test
        void auditorsGetTheirRolesLimit() throws Exception {
            HttpResponse<String> res = get("/api/v1/accounts", bearer(TestTokens.valid("aud", "AUDITOR")));
            // Applicable: IP (5) and the auditor's client limit (4); the operators' 3 doesn't apply.
            assertThat(res.headers().firstValue("RateLimit-Limit")).hasValue("4");
            assertThat(res.headers().firstValue("RateLimit-Remaining")).hasValue("3");
        }

        @Test
        void forgedExpiredOrForeignTokensAreRefusedAtTheEdgeAtNoCost() throws Exception {
            for (String token : new String[] {
                    TestTokens.signedWith("an-attacker-s-own-secret-0123456789abcdef", "aud", "AUDITOR"),
                    TestTokens.expired("aud", "AUDITOR"),
                    TestTokens.fromIssuer("someone-else", "aud", "AUDITOR"),
                    "garbage"}) {
                HttpResponse<String> res = get("/api/v1/accounts", bearer(token));
                assertThat(res.statusCode()).isEqualTo(401);
                // Same as the ledger's own 401, so the portal treats both alike; Bearer, never Basic.
                assertThat(res.headers().firstValue("WWW-Authenticate")).hasValue("Bearer realm=\"ledger\", error=\"invalid_token\"");
                assertThat(res.body()).contains("\"type\":\"https://ledger.example/problems/unauthorized\"");
                assertThat(res.headers().firstValue("RateLimit-Limit")).as("not rate limited: refused first").isEmpty();
            }
            assertThat(ledger.hits()).isZero();
            assertThat(redis.keys("rl:b:*").collectList().block()).as("no Redis work for a bad token").isEmpty();
        }

        @Test
        void basicCredentialsAreStillForwardedForTheLedgerToCheck() throws Exception {
            assertThat(get("/api/v1/accounts", "Basic " + b64("operator:wrong")).statusCode()).isEqualTo(200);
            assertThat(ledger.hits()).isEqualTo(1);
        }
    }

    @Nested
    class Routes {

        @Test
        void moneyMovingPostsUseTheMoneyPolicyAndLeaveReadsAlone() throws Exception {
            String token = bearer(TestTokens.valid("op", "OPERATOR"));
            for (int i = 0; i < 10; i++) { // money: 10 per client in a burst
                HttpResponse<String> res = post("/api/v1/transfers", token);
                assertThat(res.statusCode()).isEqualTo(200);
                assertThat(res.headers().firstValue("Gateway-RateLimit-Policy")).hasValue("money");
            }
            assertThat(post("/api/v1/transfers", token).statusCode()).isEqualTo(429);
            assertThat(post("/api/v1/transactions/0b0e-anything/reversals", token).statusCode())
                    .as("reversals share the money policy").isEqualTo(429);

            HttpResponse<String> read = get("/api/v1/accounts", token);
            assertThat(read.statusCode()).as("reads have their own allowance").isEqualTo(200);
            assertThat(read.headers().firstValue("Gateway-RateLimit-Policy")).hasValue("default");
        }

        @Test
        void loginAttemptsAreAStrictQuotaPerMinute() throws Exception {
            String auth = "Basic " + b64("operator:guess");
            for (int i = 0; i < 5; i++) { // auth: 5 per credential per minute (sliding window)
                assertThat(post("/api/v1/auth/token", auth).statusCode()).isEqualTo(200);
            }
            HttpResponse<String> refused = post("/api/v1/auth/token", auth);
            assertThat(refused.statusCode()).isEqualTo(429);
            assertThat(refused.headers().firstValue("Gateway-RateLimit-Policy")).hasValue("auth");
            assertThat(Long.parseLong(refused.headers().firstValue("Retry-After").orElseThrow())).isBetween(55L, 60L);
        }

        @Test
        void bulkOperationsUseTheBulkPolicy() throws Exception {
            HttpResponse<String> res = post("/api/v1/reconciliation/runs", bearer(TestTokens.valid("rec", "RECONCILER")));
            assertThat(res.headers().firstValue("Gateway-RateLimit-Policy")).hasValue("bulk");
            assertThat(res.headers().firstValue("RateLimit-Limit")).hasValue("6");
        }
    }

    @Nested
    class RuntimeOverrides {

        @Test
        void anOverrideTakesEffectOnTheNextRequestAndResetRestoresTheDefault() throws Exception {
            HttpResponse<String> put = admin("PUT", "/admin/ratelimits/default", """
                    {"limits":[{"key":"client","algorithm":"sliding-window","capacity":1,"window":"PT1M"}]}""");
            assertThat(put.statusCode()).as(put.body()).isEqualTo(200);
            assertThat(put.body()).contains("\"overridden\":true").contains("\"algorithm\":\"sliding-window\"");

            assertThat(get("/api/v1/accounts", basic("alice")).statusCode()).isEqualTo(200);
            HttpResponse<String> refused = get("/api/v1/accounts", basic("alice"));
            assertThat(refused.statusCode()).isEqualTo(429);
            assertThat(refused.headers().firstValue("RateLimit-Limit")).hasValue("1");

            assertThat(admin("GET", "/admin/ratelimits", null).body()).contains("\"overridden\":true");

            HttpResponse<String> reset = admin("DELETE", "/admin/ratelimits/default", null);
            assertThat(reset.statusCode()).isEqualTo(200);
            assertThat(reset.body()).contains("\"overridden\":false");
            assertThat(get("/api/v1/accounts", basic("bob")).headers().firstValue("RateLimit-Limit")).hasValue("3");
        }

        @Test
        void invalidOverridesAreRejectedWith400AndAReasonAndChangeNothing() throws Exception {
            Map<String, String> cases = Map.of(
                    "{\"limits\":[{\"key\":\"client\",\"capacity\":5,\"refillPerSecond\":1,\"cost\":9}]}", "cost must be between",
                    "{\"limits\":[{\"key\":\"client\",\"capacty\":5,\"refillPerSecond\":1}]}", "capacity is required",
                    "{\"limits\":[{\"key\":\"client\",\"capacity\":5,\"refillPerSecond\":1,\"burst\":2}]}", "burst",
                    "{\"limits\":[]}", "no limits",
                    "{\"limits\":", "not valid JSON");
            for (var c : cases.entrySet()) {
                HttpResponse<String> res = admin("PUT", "/admin/ratelimits/default", c.getKey());
                assertThat(res.statusCode()).as(c.getKey()).isEqualTo(400);
                assertThat(res.headers().firstValue("Content-Type")).hasValue("application/problem+json");
                assertThat(res.body()).as(c.getKey()).contains(c.getValue());
            }
            assertThat(get("/api/v1/accounts", basic("alice")).headers().firstValue("RateLimit-Limit")).hasValue("3");
        }

        @Test
        void unknownPoliciesAre404() throws Exception {
            assertThat(admin("GET", "/admin/ratelimits/nope", null).statusCode()).isEqualTo(404);
            assertThat(admin("PUT", "/admin/ratelimits/nope",
                    "{\"limits\":[{\"key\":\"ip\",\"capacity\":5,\"refillPerSecond\":1}]}").statusCode()).isEqualTo(404);
            assertThat(admin("DELETE", "/admin/ratelimits/nope", null).statusCode()).isEqualTo(404);
        }

        @Test
        void theAdminEndpointIsNotOnThePublicPort() throws Exception {
            assertThat(get("/admin/ratelimits", null).statusCode()).isEqualTo(404);
        }
    }

    // --- helpers -----------------------------------------------------------------------------

    HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    HttpResponse<String> get(String path, String authorization) throws Exception {
        HttpRequest.Builder b = request(path);
        if (authorization != null) {
            b.header("Authorization", authorization);
        }
        return send(b.build());
    }

    HttpResponse<String> post(String path, String authorization) throws Exception {
        return send(request(path).header("Authorization", authorization)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build());
    }

    HttpResponse<String> admin(String method, String path, String json) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + path));
        if (json != null) {
            b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(json));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return send(b.build());
    }

    HttpResponse<String> send(HttpRequest req) throws Exception {
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    static String basic(String user) {
        return "Basic " + b64(user + ":" + user);
    }

    static String bearer(String token) {
        return "Bearer " + token;
    }

    static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }
}
