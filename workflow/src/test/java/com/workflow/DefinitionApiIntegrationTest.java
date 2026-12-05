package com.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.workflow.Api.Response;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DefinitionApiIntegrationTest {

    static final String REVIEW = """
            {"name": "large-transfer-review",
             "description": "Approve big transfers; a rejection reverses them.",
             "trigger": {"event": "journal.transaction.posted",
                         "when": [{"path": "/entries/0/amountMinorUnits", "op": "gte", "value": 100000}]},
             "steps": [
               {"id": "review", "type": "approval", "timeout": "P1D",
                "on": {"approved": "done", "rejected": "reverse", "timeout": "reverse"}},
               {"id": "reverse", "type": "ledger.reverse", "next": "done"},
               {"id": "done", "type": "end"}]}""";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcClient jdbc;

    Api api;
    String acme;
    String globex;

    @BeforeEach
    void tenants() {
        api = new Api(port);
        acme = api.tenant("acme-" + UUID.randomUUID());
        globex = api.tenant("globex-" + UUID.randomUUID());
    }

    @Test
    void uploadingTheSameNameAddsVersions() {
        Response v1 = api.post("/api/v1/definitions", REVIEW, acme);
        Response v2 = api.post("/api/v1/definitions", REVIEW.replace("P1D", "PT12H"), acme);

        assertThat(v1.status()).isEqualTo(201);
        assertThat(v1.body().get("version").asInt()).isEqualTo(1);
        assertThat(v1.body().get("triggerEvent").asString()).isEqualTo("journal.transaction.posted");
        assertThat(v1.raw().headers().firstValue("Location")).hasValue("/api/v1/definitions/large-transfer-review/versions/1");
        assertThat(v2.body().get("version").asInt()).isEqualTo(2);

        Response latest = api.get("/api/v1/definitions", acme);
        assertThat(latest.body()).hasSize(1);
        assertThat(latest.body().get(0).at("/definition/steps/0/timeout").asString()).isEqualTo("PT12H");

        Response versions = api.get("/api/v1/definitions/large-transfer-review", acme);
        assertThat(versions.body()).extracting(n -> n.get("version").asInt()).containsExactly(2, 1);
        Response first = api.get("/api/v1/definitions/large-transfer-review/versions/1", acme);
        assertThat(first.body().at("/definition/steps/0/timeout").asString()).isEqualTo("P1D");
        assertThat(first.body().get("definition").has("assignee")).as("nulls are not stored").isFalse();
    }

    @Test
    void tenantsCannotSeeEachOthersDefinitions() {
        api.post("/api/v1/definitions", REVIEW, acme);

        assertThat(api.get("/api/v1/definitions", globex).body()).isEmpty();
        assertThat(api.get("/api/v1/definitions/large-transfer-review", globex).status()).isEqualTo(404);

        // The same name in another tenant is a separate definition, starting at version 1.
        assertThat(api.post("/api/v1/definitions", REVIEW, globex).body().get("version").asInt()).isEqualTo(1);
    }

    @Test
    void anInvalidDefinitionListsEveryProblem() {
        Response r = api.post("/api/v1/definitions", """
                {"name": "x", "trigger": {"event": "journal.transaction.posted"},
                 "steps": [{"id": "a", "type": "wait", "next": "b"}, {"id": "a", "type": "end"}]}""", acme);

        assertThat(r.status()).isEqualTo(400);
        assertThat(r.raw().headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(r.body().get("type").asString()).isEqualTo("https://ledger.example/problems/invalid-definition");
        assertThat(r.body().get("errors")).extracting(e -> e.get("path").asString())
                .containsExactlyInAnyOrder("steps[1].id", "steps[0].duration", "steps[0].next");
    }

    @Test
    void aMisspelledFieldIsAnErrorNotSilentlyIgnored() {
        Response r = api.post("/api/v1/definitions", REVIEW.replace("\"timeout\": \"P1D\"", "\"tiemout\": \"P1D\""), acme);

        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body().at("/errors/0/path").asString()).isEqualTo("steps[0].tiemout");
    }

    @Test
    void storedVersionsCannotBeChanged() {
        api.post("/api/v1/definitions", REVIEW, acme);

        assertThatThrownBy(() -> jdbc.sql("update workflow_definitions set version = 99").update())
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.sql("delete from workflow_definitions").update())
                .hasMessageContaining("append-only");
    }

    @Test
    void theApiNeedsAValidTenantKeyAndAdminNeedsTheAdminToken() {
        Response noKey = api.send("GET", "/api/v1/definitions", null);
        assertThat(noKey.status()).isEqualTo(401);
        assertThat(noKey.raw().headers().firstValue("WWW-Authenticate")).hasValue("Bearer realm=\"workflow\"");
        assertThat(api.get("/api/v1/definitions", "wf_not-a-real-key").status()).isEqualTo(401);

        assertThat(api.send("POST", "/admin/tenants", "{\"name\": \"evil\"}").status()).isEqualTo(401);
        assertThat(api.send("POST", "/admin/tenants", "{\"name\": \"evil\"}", "X-Admin-Token", "guess").status())
                .isEqualTo(401);
        assertThat(api.send("GET", "/actuator/health", null).status()).isEqualTo(200);
    }

    @Test
    void tenantNamesAreUniqueAndKeysAreStoredOnlyAsHashes() {
        String name = "initech-" + UUID.randomUUID();
        String key = api.tenant(name);

        Response again = api.send("POST", "/admin/tenants", "{\"name\": \"" + name + "\"}", "X-Admin-Token", Api.ADMIN_TOKEN);
        assertThat(again.status()).isEqualTo(409);
        assertThat(key).startsWith("wf_");
        assertThat(jdbc.sql("select count(*) from tenants where api_key_hash = ?").param(key).query(Long.class).single())
                .isZero();
    }
}
