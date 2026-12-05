package com.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;

/** Operators signing in with the ledger's token; the instance search the portal uses; the Prometheus endpoint. */
class OperatorAndMetricsIntegrationTest extends IntegrationTest {

    static final String SECRET = "dev-only-secret-change-me-0123456789abcdef";

    static String token(String subject, List<String> roles, String issuer, String secret, Instant expires) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder()
                    .subject(subject).issuer(issuer).claim("roles", roles)
                    .issueTime(new Date()).expirationTime(Date.from(expires)).build());
            jwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String operator(String subject) {
        return token(subject, List.of("OPERATOR"), "ledger", SECRET, Instant.now().plusSeconds(600));
    }

    Api api;

    @BeforeEach
    void setUp() {
        api = api();
    }

    Api.Response asBearer(String method, String path, String body, String token) {
        return api.send(method, path, body, "Authorization", "Bearer " + token);
    }

    @Nested
    class OperatorSignIn {

        @Test
        void aLedgerOperatorTokenOpensTheAdminEndpoints() {
            Api.Response r = asBearer("POST", "/admin/tenants", "{\"name\": \"op-" + UUID.randomUUID() + "\"}", operator("olga"));
            assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
            assertThat(asBearer("GET", "/admin/tenants", null, operator("olga")).status()).isEqualTo(200);
        }

        @Test
        void otherRolesAreForbidden() {
            String auditor = token("audrey", List.of("AUDITOR", "RECONCILER"), "ledger", SECRET, Instant.now().plusSeconds(600));
            Api.Response r = asBearer("GET", "/admin/tenants", null, auditor);
            assertThat(r.status()).isEqualTo(403);
            assertThat(r.body().get("detail").asString()).contains("OPERATOR");
        }

        @Test
        void forgedExpiredOrForeignTokensAreUnauthorized() {
            Instant later = Instant.now().plusSeconds(600);
            String forged = token("mallory", List.of("OPERATOR"), "ledger", "a-different-secret-of-at-least-32-bytes!!", later);
            String expired = token("olga", List.of("OPERATOR"), "ledger", SECRET, Instant.now().minusSeconds(600));
            String foreign = token("olga", List.of("OPERATOR"), "someone-else", SECRET, later);
            for (String t : List.of(forged, expired, foreign, "not.a.jwt")) {
                Api.Response r = asBearer("GET", "/admin/tenants", null, t);
                assertThat(r.status()).as(t).isEqualTo(401);
                assertThat(r.raw().headers().firstValue("WWW-Authenticate")).isPresent();
            }
            assertThat(api.send("GET", "/admin/tenants", null).status()).isEqualTo(401);
        }

        @Test
        void aTenantKeyIsNotAnOperatorToken() {
            String key = api.tenant("t-" + UUID.randomUUID());
            assertThat(asBearer("GET", "/admin/tenants", null, key).status()).isEqualTo(401);
        }

        @Test
        void anOperatorTokenIsNotATenantKey() {
            assertThat(asBearer("GET", "/api/v1/instances", null, operator("olga")).status()).isEqualTo(401);
        }

        @Test
        void aWrongAdminTokenIsRefusedEvenWithAValidOperatorToken() {
            Api.Response r = api.send("GET", "/admin/tenants", null,
                    "X-Admin-Token", "guess-guess-guess", "Authorization", "Bearer " + operator("olga"));
            assertThat(r.status()).isEqualTo(401);
        }
    }

    @Test
    void theTenantEndpointSaysWhoseKeyItIs() {
        String name = "who-" + UUID.randomUUID();
        Api.Tenant t = api.createTenant(name);
        Api.Response me = api.get("/api/v1/tenant", t.apiKey());
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.body().get("id").asString()).isEqualTo(t.id().toString());
        assertThat(me.body().get("name").asString()).isEqualTo(name);
        assertThat(api.get("/api/v1/tenant", "wf_not-a-real-key").status()).isEqualTo(401);
    }

    @Nested
    class InstanceSearch {

        @Test
        void findsATransactionsInstancesByAggregateId() {
            String tenant = api.tenant("t-" + UUID.randomUUID());
            String marker = "m-" + UUID.randomUUID();
            upload(tenant, scoped("""
                    {"name": "noop", "trigger": {"event": "journal.transaction.posted"},
                     "steps": [{"id": "end", "type": "end"}]}""", marker));
            UUID tx = UUID.randomUUID();
            UUID event = post(tx, 0, "GBP", marker);
            post(UUID.randomUUID(), 0, "GBP", marker);

            var items = api.get("/api/v1/instances?aggregateId=" + tx, tenant).body().get("items");
            assertThat(items).hasSize(1);
            assertThat(items.get(0).get("eventId").asString()).isEqualTo(event.toString());
            assertThat(items.get(0).get("aggregateId").asString()).isEqualTo(tx.toString());
            assertThat(api.get("/api/v1/instances?aggregateId=" + UUID.randomUUID(), tenant).body().get("items")).isEmpty();
            assertThat(api.get("/api/v1/instances?aggregateId=nope", tenant).status()).isEqualTo(400);
        }
    }

    @Nested
    class Metrics {

        @Value("${local.management.port}")
        int managementPort;

        String scrape() throws Exception {
            HttpResponse<String> r = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/actuator/prometheus")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(r.statusCode()).isEqualTo(200);
            return r.body();
        }

        @Test
        void aFinishedWorkflowShowsUpOnTheManagementPortOnly() throws Exception {
            String name = "metrics-" + UUID.randomUUID().toString().substring(0, 8);
            String tenant = api.tenant(name);
            String marker = "m-" + UUID.randomUUID();
            upload(tenant, scoped("""
                    {"name": "quick", "trigger": {"event": "journal.transaction.posted"},
                     "steps": [{"id": "end", "type": "end"}]}""", marker));
            post(UUID.randomUUID(), 0, "GBP", marker);
            engine.runDue();
            engine.runDue();

            String body = scrape();
            assertThat(body).contains("application=\"workflow\"");
            assertThat(body).containsPattern(
                    "workflow_instances_started_total\\{[^}]*tenant=\"" + name + "\"[^}]*\\} 1\\.0");
            assertThat(body).containsPattern(
                    "workflow_instances_finished_total\\{[^}]*status=\"COMPLETED\"[^}]*tenant=\"" + name + "\"[^}]*\\} 1\\.0");
            assertThat(body).containsPattern("workflow_instance_e2e_seconds_bucket\\{[^}]*tenant=\"" + name + "\"");
            assertThat(body).contains("workflow_steps_seconds_count", "workflow_claim_seconds_count", "workflow_events_total");

            // The public port doesn't serve it.
            assertThat(api.send("GET", "/actuator/prometheus", null).status()).isEqualTo(404);
            HttpResponse<String> health = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + "/actuator/health")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(health.statusCode()).isEqualTo(200);
        }
    }
}
