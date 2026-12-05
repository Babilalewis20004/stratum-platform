package com.labelling.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.labelling.Api;
import com.labelling.IntegrationTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Items whose labellers disagree get more annotations, up to a limit; then they are disputed. */
class AdaptiveOverlapIntegrationTest extends IntegrationTest {

    static final JsonMapper JSON = JsonMapper.builder().build();

    UUID project;
    UUID item;

    /** Overlap 3, up to 5, and the most popular label needs 70% of the votes. */
    void oneItem() {
        String body = """
                {"name": "%s", "kind": "CLASSIFICATION", "labels": ["a", "b"], "overlap": 3, "maxOverlap": 5, "minAgreement": 0.7}"""
                .formatted(unique("adaptive"));
        project = UUID.fromString(api.admin("POST", "/admin/projects", body).expect(201).body().get("id").asString());
        api.importItems(project, "{\"externalId\": \"x\", \"text\": \"is this a or b?\"}").expect(200);
        item = jdbc.sql("select id from items where project_id = ?").param(project).query(UUID.class).single();
    }

    /** A new labeller takes the item and answers it. */
    void vote(String label) {
        Api.Labeller l = api.labeller(unique("voter"));
        api.submit(api.next(project, l).expect(200).body(), l, "{\"label\": \"" + label + "\"}").expect(201);
    }

    record State(String status, int requiredAnnotations, int annotationCount) {}

    State state() {
        return jdbc.sql("select status, required_annotations, annotation_count from items where id = ?").param(item)
                .query(State.class).single();
    }

    long events() {
        return jdbc.sql("select count(*) from outbox_events where aggregate_id = ?").param(item).query(Long.class).single();
    }

    @Test
    void aUnanimousItemIsDoneAtItsOverlap() {
        oneItem();
        vote("a");
        vote("a");
        vote("a");
        assertThat(state()).isEqualTo(new State("COMPLETE", 3, 3));
    }

    @Test
    void aSplitItemGetsOneMoreAnnotationAtATimeUntilItsLabellersAgree() {
        oneItem();
        vote("a");
        vote("b");
        vote("a");
        assertThat(state()).as("2 of 3 is under 70%: one more").isEqualTo(new State("OPEN", 4, 3));
        vote("a");
        assertThat(state()).as("3 of 4 is enough").isEqualTo(new State("COMPLETE", 4, 4));
        assertThat(events()).isZero();
    }

    @Test
    void anItemThatNeverAgreesIsDisputedOnceWithAnEventForTheWorkflowEngine() {
        oneItem();
        vote("a");
        vote("b");
        vote("a");
        vote("b"); // a tie: never agreement
        assertThat(state()).isEqualTo(new State("OPEN", 5, 4));
        vote("b"); // 3 of 5 is 60%, and 5 is the most
        assertThat(state()).isEqualTo(new State("DISPUTED", 5, 5));
        assertThat(api.next(project, api.labeller(unique("late"))).status()).isEqualTo(204);

        record Event(String eventType, String aggregateType, String payload) {}
        Event e = jdbc.sql("select event_type, aggregate_type, payload::text as payload from outbox_events where aggregate_id = ?")
                .param(item).query(Event.class).single();
        assertThat(e.eventType()).isEqualTo("labelling.item.disputed");
        assertThat(e.aggregateType()).isEqualTo("item");
        JsonNode payload = JSON.readTree(e.payload());
        assertThat(payload.get("projectId").asString()).isEqualTo(project.toString());
        assertThat(payload.get("externalId").asString()).isEqualTo("x");
        assertThat(payload.get("annotations").asInt()).isEqualTo(5);
        assertThat(payload.get("agreement").asDouble()).isEqualTo(0.6);
        assertThat(payload.get("votes").toString()).isEqualTo("{\"a\":2,\"b\":3}");
        assertThat(payload.get("reason").asString()).isEqualTo("the most popular answer had 60% of 5 annotations; 70% was needed");

        JsonNode stats = api.admin("GET", "/admin/projects/" + project + "/stats", null).expect(200).body();
        assertThat(stats.get("disputed").asInt()).isEqualTo(1);
        assertThat(stats.get("complete").asInt()).isZero();
    }

    @Test
    void anOperatorResolvesADisputeOnceAndTheResultsSayWho() {
        oneItem();
        for (String label : List.of("a", "b", "a", "b", "b")) {
            vote(label);
        }
        JsonNode disputes = api.admin("GET", "/admin/projects/" + project + "/disputes", null).expect(200).body();
        assertThat(disputes).hasSize(1);
        assertThat(disputes.get(0).get("resolution").isNull()).isTrue();

        String path = "/admin/projects/" + project + "/items/" + item + "/resolution";
        String olga = "Bearer " + Api.operatorToken("olga");
        Api.Response invalid = api.send("POST", path, "{\"answer\": {\"label\": \"c\"}}", "application/json", "Authorization", olga);
        assertThat(invalid.status()).isEqualTo(400);
        JsonNode resolved = api.send("POST", path, "{\"answer\": {\"label\": \"a\"}}", "application/json", "Authorization", olga)
                .expect(200).body();
        assertThat(resolved.get("resolution").toString()).isEqualTo("{\"label\":\"a\"}");
        assertThat(resolved.get("resolvedBy").asString()).isEqualTo("olga");
        Api.Response again = api.send("POST", path, "{\"answer\": {\"label\": \"b\"}}", "application/json", "Authorization", olga);
        assertThat(again.status()).isEqualTo(409);
        assertThat(again.body().get("type").asString()).endsWith("/already-resolved");

        JsonNode line = JSON.readTree(api.admin("GET", "/admin/projects/" + project + "/results", null).raw().body().strip());
        assertThat(line.get("status").asString()).isEqualTo("DISPUTED");
        assertThat(line.get("consensus").get("label").asString()).as("the vote said b").isEqualTo("b");
        assertThat(line.get("resolution").get("label").asString()).as("the operator said a").isEqualTo("a");
    }

    @Test
    void onlyADisputedItemCanBeResolved() {
        oneItem();
        vote("a");
        vote("a");
        vote("a");
        Api.Response r = api.admin("POST", "/admin/projects/" + project + "/items/" + item + "/resolution", "{\"answer\": {\"label\": \"a\"}}");
        assertThat(r.status()).isEqualTo(409);
        assertThat(r.body().get("type").asString()).endsWith("/not-disputed");
        assertThat(api.admin("POST", "/admin/projects/" + project + "/items/" + UUID.randomUUID() + "/resolution",
                "{\"answer\": {\"label\": \"a\"}}").status()).isEqualTo(404);
    }

    @Test
    void adaptiveSettingsAreValidated() {
        String base = "{\"name\": \"%s\", \"kind\": \"CLASSIFICATION\", \"labels\": [\"a\", \"b\"], \"overlap\": 3, ";
        assertThat(api.admin("POST", "/admin/projects", base.formatted(unique("p")) + "\"maxOverlap\": 5}").body().get("detail").asString())
                .contains("needs minAgreement");
        assertThat(api.admin("POST", "/admin/projects", base.formatted(unique("p")) + "\"maxOverlap\": 2, \"minAgreement\": 0.7}").status())
                .isEqualTo(400);
        assertThat(api.admin("POST", "/admin/projects", base.formatted(unique("p")) + "\"maxOverlap\": 5, \"minAgreement\": 0.5}").body()
                .get("detail").asString()).contains("more than 0.5");
    }

    @Test
    void theDatabaseOnlyLetsTheRequirementGrowByOneUpToTheMaximumAndAResolutionBeWrittenOnce() {
        oneItem();
        assertThat(attempt("update items set required_annotations = 5 where id = '" + item + "'")).contains("one more annotation at a time");
        assertThat(attempt("update items set required_annotations = 2 where id = '" + item + "'")).contains("one more annotation at a time");
        assertThat(attempt("update items set required_annotations = 4 where id = '" + item + "'")).isEqualTo("allowed");
        assertThat(attempt("update items set required_annotations = 5 where id = '" + item + "'")).isEqualTo("allowed");
        assertThat(attempt("update items set required_annotations = 6 where id = '" + item + "'")).contains("up to 5");
        String resolve = "update items set resolution = '{\"label\": \"a\"}', resolved_by = 'x', resolved_at = now() where id = '" + item + "'";
        assertThat(attempt(resolve)).contains("only a disputed item");
        jdbc.sql("update items set status = 'DISPUTED' where id = ?").param(item).update();
        assertThat(attempt(resolve)).isEqualTo("allowed");
        assertThat(attempt("update items set resolution = '{\"label\": \"b\"}' where id = '" + item + "'")).contains("already resolved");
    }

    private String attempt(String sql) {
        try {
            appJdbc.sql(sql).update();
            return "allowed";
        } catch (org.springframework.dao.DataAccessException e) {
            return e.getMostSpecificCause().getMessage();
        }
    }
}
