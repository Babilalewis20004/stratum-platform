package com.labelling;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Who may do what, projects and their schema, and importing items. */
class ProjectApiIntegrationTest extends IntegrationTest {

    @Test
    void operatorsSignInWithTheLedgersTokenOrTheAdminToken() {
        String body = "{\"name\": \"" + unique("ann") + "\"}";
        Api.Response r = api.send("POST", "/admin/labellers", body, "application/json",
                "Authorization", "Bearer " + Api.operatorToken("olga"));
        assertThat(r.status()).isEqualTo(201);
        assertThat(r.body().get("apiKey").asString()).startsWith("lb_");

        String auditor = Api.token("audrey", List.of("AUDITOR"), "ledger", Api.JWT_SECRET, Instant.now().plusSeconds(600));
        assertThat(api.send("GET", "/admin/projects", null, null, "Authorization", "Bearer " + auditor).status()).isEqualTo(403);
        String forged = Api.token("olga", List.of("OPERATOR"), "ledger", "another-secret-that-is-at-least-32-bytes", Instant.now().plusSeconds(600));
        assertThat(api.send("GET", "/admin/projects", null, null, "Authorization", "Bearer " + forged).status()).isEqualTo(401);
        assertThat(api.send("GET", "/admin/projects", null, null, "X-Admin-Token", "guess-guess-guess").status()).isEqualTo(401);
        assertThat(api.send("GET", "/admin/projects", null, null).status()).isEqualTo(401);
    }

    @Test
    void labellersUseTheirOwnKeyAndOnlyOnTheLabellerApi() {
        Api.Labeller l = api.labeller(unique("lab"));
        assertThat(api.send("GET", "/api/v1/projects", null, null, "Authorization", "Bearer " + l.key()).status()).isEqualTo(200);
        assertThat(api.send("GET", "/admin/projects", null, null, "Authorization", "Bearer " + l.key()).status()).isEqualTo(401);
        assertThat(api.send("GET", "/api/v1/projects", null, null, "Authorization", "Bearer lb_not-a-real-key").status()).isEqualTo(401);
        assertThat(api.send("GET", "/api/v1/projects", null, null, "Authorization", "Bearer " + Api.operatorToken("olga")).status())
                .isEqualTo(401);
    }

    @Test
    void keysAreStoredOnlyAsHashes() {
        Api.Labeller l = api.labeller(unique("lab"));
        assertThat(jdbc.sql("select count(*) from labellers where api_key_hash = ? or name = ?").params(l.key(), l.key())
                .query(Long.class).single()).isZero();
        assertThat(api.admin("POST", "/admin/labellers", "{\"name\": \"" + name(l) + "\"}").status()).isEqualTo(409);
    }

    private String name(Api.Labeller l) {
        return jdbc.sql("select name from labellers where id = ?").param(l.id()).query(String.class).single();
    }

    @Test
    void aProjectsSchemaIsValidated() {
        Api.Response bad = api.admin("POST", "/admin/projects", """
                {"name": "x", "kind": "SPANS", "labels": ["PER", "PER", "bad/label"], "overlap": 11}""");
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.body().get("detail").asString()).contains("appears twice", "bad/label", "overlap");
        assertThat(api.admin("POST", "/admin/projects", "{\"name\": \"x\", \"kind\": \"BOXES\", \"labels\": [\"a\", \"b\"]}").status())
                .isEqualTo(400);

        String name = unique("sentiment");
        UUID id = api.project(name, "CLASSIFICATION", List.of("positive", "negative"), 3);
        JsonNode p = api.admin("GET", "/admin/projects/" + id, null).expect(200).body();
        assertThat(p.get("labels").toString()).isEqualTo("[\"positive\",\"negative\"]");
        assertThat(p.get("overlap").asInt()).isEqualTo(3);
        assertThat(api.admin("POST", "/admin/projects", "{\"name\": \"" + name + "\", \"kind\": \"SPANS\", \"labels\": [\"a\", \"b\"]}").status())
                .isEqualTo(409);
    }

    @Test
    void importingTheSameFileTwiceAddsNothing() {
        UUID p = api.project(unique("p"), "CLASSIFICATION", List.of("a", "b"), 2);
        JsonNode first = api.importItems(p, jsonl(5, "hello")).expect(200).body();
        assertThat(first.get("imported").asInt()).isEqualTo(5);
        JsonNode again = api.importItems(p, jsonl(5, "hello") + "{\"externalId\": \"new\", \"text\": \"more\"}\n").expect(200).body();
        assertThat(again.get("imported").asInt()).isEqualTo(1);
        assertThat(again.get("alreadyPresent").asInt()).isEqualTo(5);
        assertThat(api.admin("GET", "/admin/projects/" + p + "/stats", null).body().get("items").asInt()).isEqualTo(6);
    }

    @Test
    void anImportWithAnyBadLineImportsNothingAndListsEveryProblem() {
        UUID p = api.project(unique("p"), "CLASSIFICATION", List.of("a", "b"), 2);
        api.importItems(p, "{\"externalId\": \"x0\", \"text\": \"original\"}").expect(200);
        Api.Response r = api.importItems(p, """
                {"externalId": "ok1", "text": "fine"}
                not json
                {"externalId": "", "text": "no id"}
                {"externalId": "ok1", "text": "duplicate in the file"}
                {"externalId": "x0", "text": "changed text"}
                {"externalId": "ok2", "text": "   "}
                """);
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body().get("errors").valueStream().map(JsonNode::asString).toList()).containsExactly(
                "line 2: not valid JSON",
                "line 3: externalId must be a string of 1 to 200 characters",
                "line 4: externalId 'ok1' appears earlier in the file",
                "line 6: text must be a non-blank string of at most 20000 characters",
                "line 5: externalId 'x0' is already in the project with a different text");
        assertThat(api.admin("GET", "/admin/projects/" + p + "/stats", null).body().get("items").asInt())
                .as("ok1, which was valid, was rolled back too").isEqualTo(1);
    }

    @Test
    void anUnknownProjectIs404() {
        assertThat(api.importItems(UUID.randomUUID(), jsonl(1, "x")).status()).isEqualTo(404);
        assertThat(api.next(UUID.randomUUID(), api.labeller(unique("lab"))).status()).isEqualTo(404);
    }

    @Test
    void theServicesOwnRoleCanNeitherDeleteNorRewriteWhatItWrote() {
        UUID p = api.project(unique("p"), "CLASSIFICATION", List.of("a", "b"), 1);
        api.importItems(p, jsonl(1, "text")).expect(200);
        assertThat(attempt("delete from items where project_id = '" + p + "'")).contains("permission denied");
        assertThat(attempt("update items set text = 'rewritten' where project_id = '" + p + "'")).contains("permission denied");
        assertThat(attempt("update projects set labels = '[\"x\", \"y\"]' where id = '" + p + "'")).contains("permission denied");
        assertThat(attempt("delete from labellers")).contains("permission denied");
    }

    private String attempt(String sql) {
        try {
            appJdbc.sql(sql).update();
            return "allowed";
        } catch (RuntimeException e) {
            Throwable root = e;
            while (root.getCause() != null) {
                root = root.getCause();
            }
            return root.getMessage();
        }
    }
}
