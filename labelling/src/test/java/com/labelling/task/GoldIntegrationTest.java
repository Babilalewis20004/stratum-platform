package com.labelling.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.labelling.Api;
import com.labelling.IntegrationTest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Gold questions: imported with their answer, mixed into everyone's work, never told apart. */
class GoldIntegrationTest extends IntegrationTest {

    static final String POS = "{\"label\": \"pos\"}";

    UUID project(int overlap, int goldEvery) {
        String body = """
                {"name": "%s", "kind": "CLASSIFICATION", "labels": ["pos", "neg"], "overlap": %d, "goldEvery": %d}"""
                .formatted(unique("gold"), overlap, goldEvery);
        return UUID.fromString(api.admin("POST", "/admin/projects", body).expect(201).body().get("id").asString());
    }

    static String gold(String externalId, String label) {
        return "{\"externalId\": \"" + externalId + "\", \"text\": \"text of " + externalId + "\", \"gold\": {\"label\": \"" + label + "\"}}\n";
    }

    static String plain(String externalId) {
        return "{\"externalId\": \"" + externalId + "\", \"text\": \"text of " + externalId + "\"}\n";
    }

    @Test
    void goldAnswersAreCheckedAtImportAndCantChangeLater() {
        UUID p = project(2, 5);
        JsonNode ok = api.importItems(p, gold("g0", "pos") + plain("n0")).expect(200).body();
        assertThat(ok.get("imported").asInt()).isEqualTo(2);
        assertThat(ok.get("gold").asInt()).isEqualTo(1);
        assertThat(api.importItems(p, gold("g0", "pos")).expect(200).body().get("alreadyPresent").asInt()).isEqualTo(1);

        Api.Response bad = api.importItems(p, gold("g1", "meh")
                + "{\"externalId\": \"g2\", \"text\": \"t\", \"gold\": {\"label\": \"pos\", \"sure\": true}}\n"
                + "{\"externalId\": \"g3\", \"text\": \"t\", \"answer\": {\"label\": \"pos\"}}\n"
                + gold("g0", "neg")
                + gold("n0", "pos"));
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.body().get("errors").valueStream().map(JsonNode::asString).toList()).containsExactly(
                "line 1: gold: label 'meh' is not one of [pos, neg]",
                "line 2: gold: sure is not a known field",
                "line 3: unknown field(s) [answer]",
                "line 4: externalId 'g0' is already in the project with a different gold answer",
                "line 5: externalId 'n0' is already in the project with a different gold answer");
    }

    @Test
    void oneTaskInEveryGoldEveryIsAGoldQuestionStartingWithTheFirst() {
        UUID p = project(1, 3);
        StringBuilder items = new StringBuilder(gold("g0", "pos") + gold("g1", "neg"));
        for (int i = 0; i < 6; i++) {
            items.append(plain("n" + i));
        }
        api.importItems(p, items.toString()).expect(200);
        Api.Labeller ana = api.labeller(unique("ana"));
        List<String> seen = new ArrayList<>();
        while (true) {
            Api.Response r = api.next(p, ana);
            if (r.status() == 204) {
                break;
            }
            JsonNode task = r.expect(200).body();
            assertThat(task.has("gold")).as("a task never says whether it is gold").isFalse();
            assertThat(task.toString()).doesNotContain("\"gold\"");
            seen.add(task.get("externalId").asString().substring(0, 1));
            api.submit(task, ana, POS).expect(201);
        }
        assertThat(String.join("", seen)).isEqualTo("gnngnnnn");
    }

    @Test
    void everyoneAnswersEachGoldQuestionWhateverTheOverlap() {
        UUID p = project(1, 10);
        api.importItems(p, gold("g0", "pos") + plain("n0") + plain("n1") + plain("n2")).expect(200);
        for (int i = 0; i < 3; i++) {
            Api.Labeller l = api.labeller(unique("l"));
            JsonNode first = api.next(p, l).expect(200).body();
            assertThat(first.get("externalId").asString()).isEqualTo("g0");
            api.submit(first, l, POS).expect(201);
            api.submit(api.next(p, l).expect(200).body(), l, POS).expect(201);
        }
        record Item(String status, int annotationCount) {}
        Item g0 = jdbc.sql("select status, annotation_count from items where project_id = ? and external_id = 'g0'")
                .param(p).query(Item.class).single();
        assertThat(g0).isEqualTo(new Item("OPEN", 3));
        assertThat(api.admin("GET", "/admin/projects/" + p + "/stats", null).body().get("complete").asInt()).isEqualTo(3);
    }

    @Test
    void goldIsOnlyMixedIntoRealWork() {
        UUID p = project(1, 2);
        api.importItems(p, gold("g0", "pos") + gold("g1", "pos") + plain("n0")).expect(200);
        Api.Labeller ana = api.labeller(unique("ana"));
        api.submit(api.next(p, ana).expect(200).body(), ana, POS).expect(201);  // g, first
        JsonNode n0 = api.next(p, ana).expect(200).body();
        assertThat(n0.get("externalId").asString()).isEqualTo("n0");
        api.submit(n0, ana, POS).expect(201);
        assertThat(api.next(p, ana).status()).as("gold is due, but there is no real work left to mix it into").isEqualTo(204);
    }

    @Test
    void theServiceCantChangeAGoldAnswer() {
        UUID p = project(1, 10);
        api.importItems(p, gold("g0", "pos")).expect(200);
        String error;
        try {
            appJdbc.sql("update items set gold = '{\"label\": \"neg\"}' where project_id = ?").param(p).update();
            error = "allowed";
        } catch (org.springframework.dao.DataAccessException e) {
            error = e.getMostSpecificCause().getMessage();
        }
        assertThat(error).contains("permission denied");
    }
}
