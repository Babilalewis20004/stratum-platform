package com.workflow.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.workflow.IntegrationTest;
import com.workflow.engine.InstanceRuntime.Claimed;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Many workers on one queue, and a worker that dies mid-instance. */
class EngineConcurrencyIntegrationTest extends IntegrationTest {

    static final String TWO_STEPS = """
            {"name": "two-steps",
             "trigger": {"event": "journal.transaction.posted"},
             "steps": [
               {"id": "route", "type": "branch",
                "cases": [{"when": [{"path": "/currency", "op": "eq", "value": "GBP"}], "next": "done"}],
                "otherwise": "done"},
               {"id": "done", "type": "end"}]}""";

    @Autowired
    InstanceRuntime runtime;
    @Autowired
    Steps steps;
    @Autowired
    EngineProperties props;

    String tenant;
    String marker = "m-" + UUID.randomUUID();

    @BeforeEach
    void setUp() {
        engine.runDue();
        tenant = api().tenant("c-" + UUID.randomUUID());
        upload(tenant, scoped(TWO_STEPS, marker));
    }

    @Test
    void eightWorkersRacingForOneHundredInstancesRunEachExactlyOnce() throws Exception {
        List<UUID> instances = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            instances.add(instanceOf(tenant, post(UUID.randomUUID(), 0, "GBP", marker)));
        }

        // Eight independent engines (as if on eight nodes), released at the same moment.
        int workers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> claimed = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            Engine node = new Engine(runtime, steps, props, clock);
            Callable<Integer> run = () -> {
                start.await();
                return node.runDue();
            };
            claimed.add(pool.submit(run));
        }
        start.countDown();
        int total = 0;
        for (Future<Integer> f : claimed) {
            total += f.get();
        }
        pool.shutdown();

        assertThat(total).as("claims across all workers").isGreaterThanOrEqualTo(100);
        for (UUID id : instances) {
            assertThat(status(id)).isEqualTo("COMPLETED");
            assertThat(count(id, "STEP_COMPLETED")).as("branch ran once for " + id).isOne();
            assertThat(count(id, "COMPLETED")).as("completed once: " + id).isOne();
        }
        assertThat(jdbc.sql("select count(*) from workflow_instances where id = any(?) and lease_token is not null")
                .param(instances.toArray(UUID[]::new)).query(Long.class).single()).as("no leases left behind").isZero();
    }

    @Test
    void aWorkerThatDiesLosesItsInstanceWhenTheLeaseExpiresAndCannotWriteAfterwards() {
        UUID id = instanceOf(tenant, post(UUID.randomUUID(), 0, "GBP", marker)); // 0: only our definition fires

        // A worker claims it, then dies (never runs it, never releases it).
        Instant now = clock.instant();
        List<Claimed> taken = runtime.claim(now, 1, "doomed-worker", now.plus(props.lease()));
        assertThat(taken).singleElement().extracting(Claimed::id).isEqualTo(id);
        Claimed stale = taken.getFirst();

        engine.runDue();
        assertThat(status(id)).as("leased: nobody else may run it yet").isEqualTo("RUNNING");
        assertThat(jdbc.sql("select lease_owner from workflow_instances where id = ?").param(id).query(String.class).single())
                .isEqualTo("doomed-worker");

        clock.advance(props.lease().plus(Duration.ofSeconds(1)));
        engine.runDue();
        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(jdbc.sql("select detail from instance_history where instance_id = ? and kind = 'RECOVERED'")
                .param(id).query(String.class).single()).startsWith("lease of doomed-worker expired; resumed by ");

        // The "dead" worker wakes up and tries to carry on: every write is refused.
        long historyBefore = historyCount(id);
        assertThat(runtime.checkpoint(stale, jdbc -> jdbc.sql("update workflow_instances set status = 'FAILED' where id = ?")
                .param(id).update())).isEqualTo(InstanceRuntime.Checkpointed.LOST);
        engine.run(stale);
        assertThat(status(id)).isEqualTo("COMPLETED");
        assertThat(historyCount(id)).isEqualTo(historyBefore);
    }

    String status(UUID id) {
        return jdbc.sql("select status from workflow_instances where id = ?").param(id).query(String.class).single();
    }

    long count(UUID id, String kind) {
        return jdbc.sql("select count(*) from instance_history where instance_id = ? and kind = ?")
                .params(id, kind).query(Long.class).single();
    }

    long historyCount(UUID id) {
        return jdbc.sql("select count(*) from instance_history where instance_id = ?").param(id).query(Long.class).single();
    }
}
