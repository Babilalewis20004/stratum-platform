package com.labelling.quality;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.labelling.Api;
import com.labelling.IntegrationTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Agreement, per-labeller quality and results, end to end through the API. */
class QualityIntegrationTest extends IntegrationTest {

    static final JsonMapper JSON = JsonMapper.builder().build();

    /**
     * Works through the project as the labeller would: for each task, answer what {@code answer}
     * says for that externalId, or skip it when it says null. Returns the externalIds seen, in order.
     */
    List<String> work(UUID project, Api.Labeller l, BiFunction<String, JsonNode, String> answer) {
        List<String> seen = new java.util.ArrayList<>();
        while (true) {
            Api.Response r = api.next(project, l);
            if (r.status() == 204) {
                return seen;
            }
            JsonNode task = r.expect(200).body();
            String externalId = task.get("externalId").asString();
            seen.add(externalId);
            String label = answer.apply(externalId, task);
            if (label == null) {
                api.release(task, l).expect(204);
            } else {
                api.submit(task, l, "{\"label\": \"" + label + "\"}").expect(201);
            }
        }
    }

    JsonNode get(UUID project, String what) {
        return api.admin("GET", "/admin/projects/" + project + "/" + what, null).expect(200).body();
    }

    /**
     * The four-coder example from Krippendorff (2011), section C, entered by four labellers
     * through the API: a judgement the paper leaves out is a skipped task. The service must
     * arrive at the paper's alpha.
     */
    @Test
    void thePublishedExampleThroughTheApi() {
        UUID project = api.project(unique("kripp"), "CLASSIFICATION", List.of("1", "2", "3", "4", "5"), 4);
        StringBuilder items = new StringBuilder();
        for (int u = 1; u <= 12; u++) {
            items.append("{\"externalId\": \"u%02d\", \"text\": \"unit %d\"}\n".formatted(u, u));
        }
        api.importItems(project, items.toString()).expect(200);
        for (Object[] coder : KrippendorffTest.FOUR_CODERS) {
            Api.Labeller l = api.labeller(unique("coder"));
            work(project, l, (externalId, task) -> {
                Object v = coder[Integer.parseInt(externalId.substring(1)) - 1];
                return v == null ? null : v.toString();
            });
        }

        JsonNode nominal = get(project, "agreement");
        assertThat(nominal.get("alpha").asDouble()).isCloseTo(0.743, within(0.0005));
        assertThat(nominal.get("unit").asString()).isEqualTo("item");
        assertThat(nominal.get("items").asInt()).isEqualTo(11);
        assertThat(nominal.get("pairableValues").asDouble()).isEqualTo(40.0);
        assertThat(get(project, "agreement?metric=interval").get("alpha").asDouble()).isCloseTo(0.849, within(0.0005));
    }

    @Test
    void intervalNeedsNumericLabels() {
        UUID project = api.project(unique("words"), "CLASSIFICATION", List.of("good", "bad"), 2);
        Api.Response r = api.admin("GET", "/admin/projects/" + project + "/agreement?metric=interval", null);
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body().get("detail").asString()).contains("numeric labels");
        assertThat(api.admin("GET", "/admin/projects/" + project + "/agreement?metric=ordinalish", null).status()).isEqualTo(400);
        assertThat(get(project, "agreement").get("alpha").isNull()).as("no annotations, no alpha").isTrue();
    }

    /**
     * Three labellers, four ordinary items and two gold questions (one in every two tasks):
     *
     * <pre>
     *           g0=pos g1=neg   n0   n1   n2   n3
     *   ana      pos    neg     pos  pos  neg  neg
     *   ben      pos    pos     pos  pos  neg  pos
     *   cy       neg    neg     neg  pos  neg  pos
     *   majority                pos  pos  neg  pos
     * </pre>
     */
    @Test
    void goldAccuracyMajorityAgreementAndResults() {
        String name = unique("sentiment");
        UUID project = UUID.fromString(api.admin("POST", "/admin/projects", """
                {"name": "%s", "kind": "CLASSIFICATION", "labels": ["pos", "neg"], "overlap": 3, "goldEvery": 2}"""
                .formatted(name)).expect(201).body().get("id").asString());
        api.importItems(project, """
                {"externalId": "g0", "text": "gold one", "gold": {"label": "pos"}}
                {"externalId": "g1", "text": "gold two", "gold": {"label": "neg"}}
                {"externalId": "n0", "text": "zero"}
                {"externalId": "n1", "text": "one"}
                {"externalId": "n2", "text": "two"}
                {"externalId": "n3", "text": "three"}
                """).expect(200);
        Map<String, Map<String, String>> answers = Map.of(
                "ana", Map.of("g0", "pos", "g1", "neg", "n0", "pos", "n1", "pos", "n2", "neg", "n3", "neg"),
                "ben", Map.of("g0", "pos", "g1", "pos", "n0", "pos", "n1", "pos", "n2", "neg", "n3", "pos"),
                "cy", Map.of("g0", "neg", "g1", "neg", "n0", "neg", "n1", "pos", "n2", "neg", "n3", "pos"));
        Map<UUID, String> who = new java.util.HashMap<>();
        for (String person : List.of("ana", "ben", "cy")) {
            Api.Labeller l = api.labeller(unique(person));
            who.put(l.id(), person);
            List<String> seen = work(project, l, (externalId, task) -> answers.get(person).get(externalId));
            assertThat(seen).as("a gold question first, then every other task while it lasts").hasSize(6);
            assertThat(seen.get(0)).startsWith("g");
            assertThat(seen.get(2)).startsWith("g");
        }

        JsonNode stats = get(project, "stats");
        assertThat(stats.get("items").asInt()).isEqualTo(4);
        assertThat(stats.get("complete").asInt()).isEqualTo(4);
        assertThat(stats.get("annotations").asInt()).isEqualTo(12);
        assertThat(stats.get("goldItems").asInt()).isEqualTo(2);
        assertThat(stats.get("goldAnswers").asInt()).isEqualTo(6);

        // Gold questions are left out: four units, alpha computed by hand.
        JsonNode agreement = get(project, "agreement");
        assertThat(agreement.get("items").asInt()).isEqualTo(4);
        assertThat(agreement.get("alpha").asDouble()).isCloseTo(0.3714, within(0.0001));

        Map<String, JsonNode> quality = new java.util.HashMap<>();
        get(project, "labellers").forEach(q -> quality.put(who.get(UUID.fromString(q.get("labellerId").asString())), q));
        assertThat(quality.get("ana").get("goldAccuracy").asDouble()).isEqualTo(1.0);
        assertThat(quality.get("ben").get("goldExact").asInt()).isEqualTo(1);
        assertThat(quality.get("ben").get("goldAnswered").asInt()).isEqualTo(2);
        assertThat(quality.get("ben").get("goldAccuracyLow").asDouble()).isCloseTo(0.0945, within(0.0001));
        assertThat(quality.get("ben").get("goldAccuracyHigh").asDouble()).isCloseTo(0.9055, within(0.0001));
        assertThat(quality.get("ana").get("submitted").asInt()).as("ordinary items only").isEqualTo(4);
        assertThat(quality.get("ana").get("majorityAgreement").asDouble()).isEqualTo(0.75);
        assertThat(quality.get("ben").get("majorityAgreement").asDouble()).isEqualTo(1.0);
        assertThat(quality.get("cy").get("majorityAgreement").asDouble()).isEqualTo(0.75);

        Api.Response results = api.admin("GET", "/admin/projects/" + project + "/results", null);
        assertThat(results.raw().headers().firstValue("Content-Type").orElseThrow()).startsWith("application/x-ndjson");
        List<JsonNode> lines = results.raw().body().lines().map(JSON::readTree).toList();
        assertThat(lines).extracting(l -> l.get("externalId").asString()).containsExactly("n0", "n1", "n2", "n3");
        JsonNode n0 = lines.getFirst();
        assertThat(n0.get("consensus").get("label").asString()).isEqualTo("pos");
        assertThat(n0.get("agreement").asDouble()).isCloseTo(2 / 3.0, within(1e-9));
        assertThat(n0.get("votes").toString()).isEqualTo("{\"neg\":1,\"pos\":2}");
        assertThat(n0.get("annotations")).hasSize(3);
        assertThat(n0.get("text").asString()).isEqualTo("zero");
    }

    @Test
    void spanAgreementAndResults() {
        UUID project = api.project(unique("ner"), "SPANS", List.of("PER", "LOC"), 2);
        api.importItems(project, "{\"externalId\": \"s1\", \"text\": \"abcdef\"}").expect(200);
        String[] answers = {
                "{\"spans\": [{\"start\": 0, \"end\": 3, \"label\": \"PER\"}]}",
                "{\"spans\": [{\"start\": 0, \"end\": 2, \"label\": \"PER\"}, {\"start\": 3, \"end\": 6, \"label\": \"LOC\"}]}"};
        for (String a : answers) {
            Api.Labeller l = api.labeller(unique("tagger"));
            api.submit(api.next(project, l).expect(200).body(), l, a).expect(201);
        }
        JsonNode agreement = get(project, "agreement");
        assertThat(agreement.get("unit").asString()).isEqualTo("character");
        assertThat(agreement.get("pairableValues").asDouble()).isEqualTo(12.0);
        // Characters: a b c d e f -> (PER,PER) (PER,PER) (PER,-) (-,LOC) (-,LOC) (-,LOC)
        Krippendorff expected = new Krippendorff(Krippendorff.Metric.NOMINAL);
        for (List<Object> c : List.<List<Object>>of(List.of("PER", "PER"), List.of("PER", "PER"), List.of("PER", ""),
                List.of("", "LOC"), List.of("", "LOC"), List.of("", "LOC"))) {
            expected.add(1, c);
        }
        assertThat(agreement.get("alpha").asDouble()).isCloseTo(expected.result().alpha(), within(1e-9));

        JsonNode line = JSON.readTree(api.admin("GET", "/admin/projects/" + project + "/results", null).raw().body().strip());
        assertThat(line.get("consensus").toString()).as("no span has a majority of two").isEqualTo("{\"spans\":[]}");
        assertThat(line.get("votes")).hasSize(3);
    }

    @Test
    void qualityIsForOperatorsOnly() {
        UUID project = api.project(unique("p"), "CLASSIFICATION", List.of("a", "b"), 1);
        Api.Labeller l = api.labeller(unique("nosy"));
        for (String what : List.of("agreement", "labellers", "results")) {
            assertThat(api.send("GET", "/admin/projects/" + project + "/" + what, null, null, "Authorization", "Bearer " + l.key())
                    .status()).isEqualTo(401);
        }
        Api.Response missing = api.admin("GET", "/admin/projects/" + UUID.randomUUID() + "/results", null);
        assertThat(missing.status()).isEqualTo(404);
        assertThat(missing.raw().headers().firstValue("Content-Type").orElseThrow()).contains("problem+json");
    }
}
