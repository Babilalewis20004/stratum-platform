package com.workflow.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.workflow.Api;
import com.workflow.IntegrationTest;
import com.workflow.engine.InstanceRuntime.Claimed;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Per-tenant concurrency quotas, exact across engines, and round-robin fairness between tenants. */
class QuotaAndFairnessIntegrationTest extends IntegrationTest {

    static final String QUICK = """
            {"name": "quick",
             "trigger": {"event": "journal.transaction.posted"},
             "steps": [{"id": "done", "type": "end"}]}""";

    @Autowired
    InstanceRuntime runtime;
    @Autowired
    EngineProperties props;

    Api api;
    final List<Claimed> claimedHere = new ArrayList<>();

    @BeforeEach
    void setUp() {
        engine.runDue();
        api = api();
    }

    @AfterEach
    void finishWhatWasClaimed() {
        claimedHere.forEach(engine::run); // leave no leases behind
        engine.runDue();
    }

    /** Repeated, because the race it guards against (a stale running count) only shows up sometimes. */
    @RepeatedTest(10)
    void aTenantNeverRunsMoreInstancesAtOnceThanItsQuotaEvenWithEightEnginesClaiming() throws Exception {
        Api.Tenant t = tenantWithInstances("capped", 10);
        assertThat(api.admin("PUT", "/admin/tenants/" + t.id() + "/quota", "{\"maxConcurrent\": 3}").status()).isEqualTo(200);

        // Eight engines claim at the same moment, each wanting up to 100.
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<List<Claimed>>> results = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String node = "node-" + i;
            results.add(pool.submit(() -> {
                start.await();
                return claim(100, node);
            }));
        }
        start.countDown();
        List<Claimed> all = new ArrayList<>();
        for (Future<List<Claimed>> f : results) {
            all.addAll(f.get());
        }
        pool.shutdown();

        assertThat(of(t, all)).as("exactly the quota, though 10 are due").hasSize(3)
                .extracting(Claimed::id).doesNotHaveDuplicates();
        assertThat(of(t, claim(100, "late-node"))).as("full: nothing more until one finishes").isEmpty();

        engine.run(of(t, all).getFirst());
        assertThat(of(t, claim(100, "late-node"))).as("one finished, one more may start").hasSize(1);
    }

    @Test
    void aNoisyTenantCannotStarveAQuietOne() {
        Api.Tenant noisy = tenantWithInstances("noisy", 30); // all older than the quiet tenant's
        Api.Tenant quiet = tenantWithInstances("quiet", 3);

        List<Claimed> batch = claim(6, "worker");

        Map<UUID, Long> perTenant = batch.stream().collect(Collectors.groupingBy(Claimed::tenantId, Collectors.counting()));
        // Oldest-first alone would hand all six to the noisy tenant. Round-robin: three each.
        assertThat(perTenant).containsEntry(noisy.id(), 3L).containsEntry(quiet.id(), 3L);
    }

    @Test
    void theOperatorSetsAndSeesQuotas() {
        Api.Tenant t = tenantWithInstances("ops", 2);

        assertThat(api.admin("PUT", "/admin/tenants/" + t.id() + "/quota", "{\"maxConcurrent\": 0}").status()).isEqualTo(400);
        assertThat(api.admin("PUT", "/admin/tenants/" + UUID.randomUUID() + "/quota", "{\"maxConcurrent\": 5}").status())
                .isEqualTo(404);
        Api.Response set = api.admin("PUT", "/admin/tenants/" + t.id() + "/quota", "{\"maxConcurrent\": 5}");
        assertThat(set.status()).isEqualTo(200);
        assertThat(set.body().get("maxConcurrent").asInt()).isEqualTo(5);

        Api.Response one = api.admin("GET", "/admin/tenants/" + t.id(), null);
        assertThat(one.body().get("due").asLong()).isEqualTo(2);
        assertThat(one.body().get("running").asLong()).isZero();
        assertThat(api.admin("GET", "/admin/tenants", null).body())
                .anyMatch(x -> x.get("id").asString().equals(t.id().toString()));
        assertThat(api.get("/admin/tenants", t.apiKey()).status()).as("a tenant key is not the operator").isEqualTo(401);
    }

    Api.Tenant tenantWithInstances(String name, int instances) {
        Api.Tenant t = api.createTenant(name + "-" + UUID.randomUUID());
        String marker = "m-" + UUID.randomUUID();
        upload(t.apiKey(), scoped(QUICK, marker));
        for (int i = 0; i < instances; i++) {
            post(UUID.randomUUID(), 0, "GBP", marker);
        }
        return t;
    }

    List<Claimed> claim(int limit, String owner) {
        Instant now = clock.instant();
        List<Claimed> c = runtime.claim(now, limit, owner, now.plus(props.lease()));
        synchronized (claimedHere) {
            claimedHere.addAll(c);
        }
        return c;
    }

    static List<Claimed> of(Api.Tenant t, List<Claimed> claimed) {
        return claimed.stream().filter(c -> c.tenantId().equals(t.id())).toList();
    }
}
