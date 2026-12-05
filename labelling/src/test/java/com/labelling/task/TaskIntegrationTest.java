package com.labelling.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.labelling.Api;
import com.labelling.IntegrationTest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** One task's life: leased, submitted, skipped or expired; and what the database itself refuses. */
class TaskIntegrationTest extends IntegrationTest {

    static final String POSITIVE = "{\"label\": \"positive\"}";
    static final Duration LEASE = Duration.ofMinutes(10);

    UUID project;
    Api.Labeller ana;
    Api.Labeller ben;
    Api.Labeller cy;

    @BeforeEach
    void setUp() {
        clock.freeze();
        project = api.project(unique("sentiment"), "CLASSIFICATION", List.of("positive", "negative"), 2);
        ana = api.labeller(unique("ana"));
        ben = api.labeller(unique("ben"));
        cy = api.labeller(unique("cy"));
    }

    @AfterEach
    void tearDown() {
        clock.unfreeze();
    }

    JsonNode next(Api.Labeller l) {
        return api.next(project, l).expect(200).body();
    }

    String status(JsonNode task) {
        return jdbc.sql("select status from assignments where id = ?").param(UUID.fromString(task.get("assignmentId").asString()))
                .query(String.class).single();
    }

    JsonNode stats() {
        return api.admin("GET", "/admin/projects/" + project + "/stats", null).expect(200).body();
    }

    @Test
    void anItemIsCompleteOnceItsOverlapOfDifferentLabellersHaveAnnotatedIt() {
        api.importItems(project, jsonl(1, "great product")).expect(200);
        JsonNode a = next(ana);
        assertThat(a.get("text").asString()).isEqualTo("great product 0");
        assertThat(a.get("project").get("labels").toString()).isEqualTo("[\"positive\",\"negative\"]");
        assertThat(Instant.parse(a.get("leasedUntil").asString())).isEqualTo(clock.instant().plus(LEASE));

        JsonNode saved = api.submit(a, ana, POSITIVE).expect(201).body();
        assertThat(saved.get("payload").toString()).isEqualTo("{\"label\":\"positive\"}");
        assertThat(api.next(project, ana).status()).as("ana has done the only item").isEqualTo(204);

        JsonNode b = next(ben);
        assertThat(b.get("itemId").asString()).isEqualTo(a.get("itemId").asString());
        api.submit(b, ben, "{\"label\": \"negative\"}").expect(201);
        assertThat(api.next(project, cy).status()).as("the item has its two annotations").isEqualTo(204);

        JsonNode s = stats();
        assertThat(s.get("complete").asInt()).isEqualTo(1);
        assertThat(s.get("annotations").asInt()).isEqualTo(2);
        assertThat(s.get("labellers").asInt()).isEqualTo(2);
    }

    @Test
    void askingAgainReturnsTheTaskYouHold() {
        api.importItems(project, jsonl(3, "t")).expect(200);
        JsonNode first = next(ana);
        JsonNode again = next(ana);
        assertThat(again.get("assignmentId")).isEqualTo(first.get("assignmentId"));
        assertThat(again.get("leaseToken")).isEqualTo(first.get("leaseToken"));
        assertThat(stats().get("activeLeases").asInt()).isEqualTo(1);
    }

    @Test
    void whileOneLabellerHoldsTheLastSlotNobodyElseGetsIt() {
        project = api.project(unique("single"), "CLASSIFICATION", List.of("positive", "negative"), 1);
        api.importItems(project, jsonl(1, "t")).expect(200);
        next(ana);
        assertThat(api.next(project, ben).status()).isEqualTo(204);
    }

    @Test
    void aSkippedItemGoesToSomeoneElseAndNeverBackToYou() {
        project = api.project(unique("single"), "CLASSIFICATION", List.of("positive", "negative"), 1);
        api.importItems(project, jsonl(1, "t")).expect(200);
        JsonNode t = next(ana);
        assertThat(api.release(t, ana).status()).isEqualTo(204);
        assertThat(api.next(project, ana).status()).isEqualTo(204);
        assertThat(next(ben).get("itemId")).isEqualTo(t.get("itemId"));
        assertThat(api.submit(t, ana, POSITIVE).status()).as("a skipped task can't be submitted").isEqualTo(409);
    }

    @Test
    void anExpiredLeasesSlotGoesToSomeoneElseAndTheLateSubmissionIsRefused() {
        project = api.project(unique("single"), "CLASSIFICATION", List.of("positive", "negative"), 1);
        api.importItems(project, jsonl(1, "t")).expect(200);
        JsonNode slow = next(ana);
        clock.advance(LEASE.plusSeconds(1));

        JsonNode b = next(ben);
        assertThat(b.get("itemId")).isEqualTo(slow.get("itemId"));
        assertThat(status(slow)).isEqualTo("EXPIRED");
        Api.Response late = api.submit(slow, ana, POSITIVE);
        assertThat(late.status()).isEqualTo(409);
        assertThat(late.body().get("type").asString()).endsWith("/lease-expired");
        api.submit(b, ben, POSITIVE).expect(201);
        assertThat(stats().get("annotations").asInt()).isEqualTo(1);
    }

    @Test
    void aLateSubmissionIsAcceptedIfNobodyWasGivenTheSlotMeanwhile() {
        api.importItems(project, jsonl(1, "t")).expect(200);
        JsonNode t = next(ana);
        clock.advance(LEASE.multipliedBy(3));
        api.submit(t, ana, POSITIVE).expect(201);
    }

    @Test
    void retakingAnExpiredTaskIssuesANewTokenAndTheOldOneStopsWorking() {
        api.importItems(project, jsonl(1, "t")).expect(200);
        JsonNode first = next(ana);
        clock.advance(LEASE.plusSeconds(1));
        JsonNode second = next(ana);
        assertThat(second.get("assignmentId")).isEqualTo(first.get("assignmentId"));
        assertThat(second.get("leaseToken")).isNotEqualTo(first.get("leaseToken"));

        Api.Response stale = api.submit(first, ana, POSITIVE);
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.body().get("type").asString()).endsWith("/stale-lease");
        api.submit(second, ana, POSITIVE).expect(201);
    }

    @Test
    void resubmittingTheSameAnswerIsHarmlessButChangingItIsRefused() {
        api.importItems(project, jsonl(1, "t")).expect(200);
        JsonNode t = next(ana);
        JsonNode saved = api.submit(t, ana, POSITIVE).expect(201).body();
        JsonNode retried = api.submit(t, ana, "{\"label\":   \"positive\"}").expect(201).body();
        assertThat(retried.get("id")).as("the stored annotation, not a second one").isEqualTo(saved.get("id"));

        Api.Response changed = api.submit(t, ana, "{\"label\": \"negative\"}");
        assertThat(changed.status()).isEqualTo(409);
        assertThat(changed.body().get("type").asString()).endsWith("/already-submitted");
        assertThat(stats().get("annotations").asInt()).isEqualTo(1);
    }

    @Test
    void anInvalidAnnotationIs400AndTheTaskStaysYours() {
        api.importItems(project, jsonl(1, "t")).expect(200);
        JsonNode t = next(ana);
        Api.Response bad = api.submit(t, ana, "{\"label\": \"meh\"}");
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.body().get("errors").get(0).asString()).contains("not one of");
        assertThat(status(t)).isEqualTo("LEASED");
        api.submit(t, ana, POSITIVE).expect(201);
    }

    @Test
    void youCantSubmitSomeoneElsesTask() {
        api.importItems(project, jsonl(1, "t")).expect(200);
        JsonNode t = next(ana);
        assertThat(api.submit(t, ben, POSITIVE).status()).isEqualTo(404);
        assertThat(api.release(t, ben).status()).isEqualTo(404);
    }

    @Test
    void itemsAreHandedOutOldestFirstAndEachLabellerSeesEachItemOnce() {
        api.importItems(project, jsonl(4, "t")).expect(200);
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 4; i++) {
            JsonNode t = next(ana);
            assertThat(seen.add(t.get("itemId").asString())).isTrue();
            api.submit(t, ana, POSITIVE).expect(201);
        }
        assertThat(api.next(project, ana).status()).isEqualTo(204);
    }

    @Test
    void spanProjectsTakeSpans() {
        UUID ner = api.project(unique("ner"), "SPANS", List.of("PER", "LOC"), 1);
        api.importItems(ner, "{\"externalId\": \"s1\", \"text\": \"Ada Lovelace worked in London\"}").expect(200);
        JsonNode t = api.next(ner, ana).expect(200).body();
        JsonNode saved = api.submit(t, ana, """
                {"spans": [{"start": 23, "end": 29, "label": "LOC"}, {"start": 0, "end": 12, "label": "PER"}]}""").expect(201).body();
        assertThat(saved.get("payload").get("spans").get(0).get("label").asString()).as("stored sorted").isEqualTo("PER");
    }

    // --- what the database refuses, whatever the service does -------------------------------

    @Test
    void theDatabaseRefusesMoreAnnotationsThanTheOverlap() {
        project = api.project(unique("single"), "CLASSIFICATION", List.of("positive", "negative"), 1);
        api.importItems(project, jsonl(1, "t")).expect(200);
        api.submit(next(ana), ana, POSITIVE).expect(201);
        UUID item = jdbc.sql("select id from items where project_id = ?").param(project).query(UUID.class).single();

        // Bypassing the service: a second assignment and annotation written directly.
        UUID assignment = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.sql("insert into assignments (id, item_id, project_id, labeller_id, status, lease_token, leased_at, leased_until) values (?, ?, ?, ?, 'LEASED', ?, ?, ?)")
                .params(assignment, item, project, ben.id(), UUID.randomUUID(), now, now).update();
        String error = attempt(() -> jdbc.sql("insert into annotations (id, item_id, labeller_id, assignment_id, payload, created_at) values (?, ?, ?, ?, '{}', ?)")
                .params(UUID.randomUUID(), item, ben.id(), assignment, now).update());
        assertThat(error).contains("already has its 1 annotation");
    }

    @Test
    void theDatabaseRefusesToChangeOrDeleteAnAnnotationEvenForItsOwner() {
        api.importItems(project, jsonl(1, "t")).expect(200);
        api.submit(next(ana), ana, POSITIVE).expect(201);
        assertThat(attempt(() -> jdbc.sql("update annotations set payload = '{\"label\": \"negative\"}' where labeller_id = ?")
                .param(ana.id()).update())).contains("cannot be changed or deleted");
        assertThat(attempt(() -> jdbc.sql("delete from annotations where labeller_id = ?").param(ana.id()).update()))
                .contains("cannot be changed or deleted");
    }

    private static String attempt(Runnable r) {
        try {
            r.run();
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
