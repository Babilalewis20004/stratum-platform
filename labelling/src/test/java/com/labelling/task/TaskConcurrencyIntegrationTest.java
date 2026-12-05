package com.labelling.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.labelling.Api;
import com.labelling.IntegrationTest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Many labellers working one project at once, over HTTP, as fast as they can. */
class TaskConcurrencyIntegrationTest extends IntegrationTest {

    static final int ITEMS = 40;
    static final int OVERLAP = 3;
    static final int LABELLERS = 12;

    /**
     * Every labeller loops "next, submit" until there is nothing left. However the requests
     * interleave, every item ends with exactly its overlap of annotations, from different labellers.
     */
    @RepeatedTest(3)
    void everyItemGetsExactlyItsOverlapFromDifferentLabellers() throws Exception {
        UUID project = api.project(unique("race"), "CLASSIFICATION", List.of("a", "b"), OVERLAP);
        api.importItems(project, jsonl(ITEMS, "item")).expect(200);
        List<Api.Labeller> labellers = new ArrayList<>();
        for (int i = 0; i < LABELLERS; i++) {
            labellers.add(api.labeller(unique("racer")));
        }

        AtomicInteger submitted = new AtomicInteger();
        Map<Integer, String> failures = new ConcurrentHashMap<>();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(LABELLERS);
        List<Future<?>> done = new ArrayList<>();
        for (Api.Labeller l : labellers) {
            done.add(pool.submit(() -> {
                start.await();
                while (true) {
                    Api.Response r = api.next(project, l);
                    if (r.status() == 204) {
                        return null;
                    }
                    if (r.status() != 200) {
                        failures.put(failures.size(), "next: " + r.status() + " " + r.raw().body());
                        return null;
                    }
                    JsonNode task = r.body();
                    Api.Response s = api.submit(task, l, "{\"label\": \"a\"}");
                    if (s.status() != 201) {
                        failures.put(failures.size(), "submit: " + s.status() + " " + s.raw().body());
                        return null;
                    }
                    submitted.incrementAndGet();
                }
            }));
        }
        start.countDown();
        for (Future<?> f : done) {
            f.get(2, TimeUnit.MINUTES);
        }
        pool.shutdown();

        assertThat(failures).isEmpty();
        assertThat(submitted.get()).isEqualTo(ITEMS * OVERLAP);
        record PerItem(long annotations, long labellers, String status, int counted) {}
        List<PerItem> items = jdbc.sql("""
                        select (select count(*) from annotations a where a.item_id = i.id) as annotations,
                               (select count(distinct a.labeller_id) from annotations a where a.item_id = i.id) as labellers,
                               i.status, i.annotation_count as counted
                          from items i where i.project_id = ?""")
                .param(project).query(PerItem.class).list();
        assertThat(items).hasSize(ITEMS).allSatisfy(i -> {
            assertThat(i.annotations()).isEqualTo(OVERLAP);
            assertThat(i.labellers()).isEqualTo(OVERLAP);
            assertThat(i.counted()).isEqualTo(OVERLAP);
            assertThat(i.status()).isEqualTo("COMPLETE");
        });
        assertThat(jdbc.sql("select count(*) from assignments where project_id = ? and status = 'LEASED'")
                .param(project).query(Long.class).single()).as("no lease left behind").isZero();
    }

    /**
     * The same race with adaptive overlap (2, up to 4, unanimity needed) and labellers who often
     * disagree: items keep growing their requirement while others are being handed out. Every item
     * ends either complete and unanimous, or disputed at exactly 4 annotations with exactly one
     * event; no item ever gets more annotations than it needs.
     */
    @RepeatedTest(3)
    void adaptiveOverlapUnderTheSameRace() throws Exception {
        String body = """
                {"name": "%s", "kind": "CLASSIFICATION", "labels": ["a", "b"], "overlap": 2, "maxOverlap": 4, "minAgreement": 1.0}"""
                .formatted(unique("adaptive-race"));
        UUID project = UUID.fromString(api.admin("POST", "/admin/projects", body).expect(201).body().get("id").asString());
        api.importItems(project, jsonl(ITEMS, "item")).expect(200);
        List<Api.Labeller> labellers = new ArrayList<>();
        for (int i = 0; i < LABELLERS; i++) {
            labellers.add(api.labeller(unique("racer")));
        }
        Map<Integer, String> failures = new ConcurrentHashMap<>();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(LABELLERS);
        List<Future<?>> done = new ArrayList<>();
        for (Api.Labeller l : labellers) {
            done.add(pool.submit(() -> {
                start.await();
                while (true) {
                    Api.Response r = api.next(project, l);
                    if (r.status() == 204) {
                        return null;
                    }
                    if (r.status() != 200) {
                        failures.put(failures.size(), "next: " + r.status() + " " + r.raw().body());
                        return null;
                    }
                    JsonNode task = r.body();
                    // Each labeller's own fixed opinion of each item: they agree about half the time.
                    String label = ((l.id() + task.get("itemId").asString()).hashCode() & 1) == 0 ? "a" : "b";
                    Api.Response s = api.submit(task, l, "{\"label\": \"" + label + "\"}");
                    if (s.status() != 201) {
                        failures.put(failures.size(), "submit: " + s.status() + " " + s.raw().body());
                        return null;
                    }
                }
            }));
        }
        start.countDown();
        for (Future<?> f : done) {
            f.get(2, TimeUnit.MINUTES);
        }
        pool.shutdown();

        assertThat(failures).isEmpty();
        record PerItem(String status, int required, int counted, long annotations, long labels, long events) {}
        List<PerItem> items = jdbc.sql("""
                        select i.status, i.required_annotations as required, i.annotation_count as counted,
                               (select count(*) from annotations a where a.item_id = i.id) as annotations,
                               (select count(distinct a.payload) from annotations a where a.item_id = i.id) as labels,
                               (select count(*) from outbox_events e where e.aggregate_id = i.id) as events
                          from items i where i.project_id = ?""")
                .param(project).query(PerItem.class).list();
        assertThat(items).hasSize(ITEMS).allSatisfy(i -> {
            assertThat(i.annotations()).isEqualTo(i.counted()).isEqualTo(i.required());
            if (i.status().equals("COMPLETE")) {
                assertThat(i.labels()).as("complete means unanimous").isEqualTo(1);
                assertThat(i.events()).isZero();
            } else {
                assertThat(i.status()).isEqualTo("DISPUTED");
                assertThat(i.required()).isEqualTo(4);
                assertThat(i.labels()).isEqualTo(2);
                assertThat(i.events()).isEqualTo(1);
            }
        });
        assertThat(items).as("the opinions split often enough to exercise both endings")
                .anySatisfy(i -> assertThat(i.status()).isEqualTo("DISPUTED"))
                .anySatisfy(i -> assertThat(i.required()).isGreaterThan(2));
    }

    /** Two tabs asking at the same moment still get one task between them. */
    @Test
    void oneLabellerAskingTwiceAtOnceHoldsOneLease() throws Exception {
        UUID project = api.project(unique("tabs"), "CLASSIFICATION", List.of("a", "b"), 1);
        api.importItems(project, jsonl(10, "item")).expect(200);
        Api.Labeller l = api.labeller(unique("tabs"));
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> answers = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            answers.add(pool.submit(() -> {
                start.await();
                return api.next(project, l).expect(200).body().get("assignmentId").asString();
            }));
        }
        start.countDown();
        List<String> ids = new ArrayList<>();
        for (Future<String> f : answers) {
            ids.add(f.get(1, TimeUnit.MINUTES));
        }
        pool.shutdown();
        assertThat(ids).containsOnly(ids.getFirst());
    }
}
