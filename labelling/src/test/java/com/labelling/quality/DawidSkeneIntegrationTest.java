package com.labelling.quality;

import static org.assertj.core.api.Assertions.assertThat;

import com.labelling.Api;
import com.labelling.IntegrationTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Dawid-Skene over a project's real annotations, through the API. */
class DawidSkeneIntegrationTest extends IntegrationTest {

    static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * Ana and ben always give the right answer (even items pos, odd ones neg); cy says pos to
     * everything. Dawid-Skene should trust ana and ben, see cy as right only when the answer
     * happens to be pos, and give every item its right label with confidence.
     */
    @Test
    void findsTheLabellerWhoAlwaysSaysTheSameThing() {
        UUID project = api.project(unique("ds"), "CLASSIFICATION", List.of("pos", "neg"), 3);
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            items.append("{\"externalId\": \"i%02d\", \"text\": \"item %d\"}\n".formatted(i, i));
        }
        api.importItems(project, items.toString()).expect(200);
        for (String person : List.of("ana", "ben", "cy")) {
            Api.Labeller l = api.labeller(unique(person));
            while (true) {
                Api.Response r = api.next(project, l);
                if (r.status() == 204) {
                    break;
                }
                JsonNode task = r.body();
                int i = Integer.parseInt(task.get("externalId").asString().substring(1));
                String truth = i % 2 == 0 ? "pos" : "neg";
                api.submit(task, l, "{\"label\": \"" + (person.equals("cy") ? "pos" : truth) + "\"}").expect(201);
            }
        }

        JsonNode report = api.admin("GET", "/admin/projects/" + project + "/dawid-skene", null).expect(200).body();
        assertThat(report.get("converged").asBoolean()).isTrue();
        assertThat(report.get("items").asInt()).isEqualTo(20);
        assertThat(report.get("changedFromMajority").asInt()).isZero();
        assertThat(report.get("priors").get("pos").asDouble()).isCloseTo(0.5, org.assertj.core.api.Assertions.within(0.01));
        JsonNode labellers = report.get("labellers");
        assertThat(labellers).hasSize(3);
        for (JsonNode l : labellers) {
            double accuracy = l.get("estimatedAccuracy").asDouble();
            if (l.get("name").asString().startsWith("cy")) {
                assertThat(accuracy).isCloseTo(0.5, org.assertj.core.api.Assertions.within(0.02));
                assertThat(l.get("confusion").get("neg").get("pos").asDouble()).as("cy calls every neg pos").isGreaterThan(0.95);
            } else {
                assertThat(accuracy).isGreaterThan(0.98);
            }
        }

        List<JsonNode> lines = api.admin("GET", "/admin/projects/" + project + "/results", null).raw().body().lines().map(JSON::readTree).toList();
        assertThat(lines).hasSize(20).allSatisfy(line -> {
            int i = Integer.parseInt(line.get("externalId").asString().substring(1));
            assertThat(line.get("dawidSkene").get("label").asString()).isEqualTo(i % 2 == 0 ? "pos" : "neg");
            assertThat(line.get("dawidSkene").get("probability").asDouble()).isGreaterThan(0.99);
        });
    }

    @Test
    void spansHaveNoDawidSkene() {
        UUID project = api.project(unique("ner"), "SPANS", List.of("PER", "LOC"), 1);
        assertThat(api.admin("GET", "/admin/projects/" + project + "/dawid-skene", null).status()).isEqualTo(400);
    }
}
