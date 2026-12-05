package com.workflow.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.workflow.IntegrationTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The background poller, with a tick so long it never comes during a test: anything that runs
 * does so because the poller was signalled.
 */
class PollerIntegrationTest extends IntegrationTest {

    static final Duration NEVER = Duration.ofHours(1);
    static final Duration SOON = Duration.ofSeconds(10);

    @Autowired
    InstanceRuntime runtime;
    @Autowired
    Steps steps;
    @Autowired
    EngineProperties props;
    @Autowired
    WorkSignal contextSignal;

    String tenant;
    String marker = "m-" + UUID.randomUUID();
    Engine node;
    EngineConfig.Poller poller;

    @BeforeEach
    void setUp() {
        engine.runDue(); // nothing left due from other tests
        tenant = api().tenant("t-" + UUID.randomUUID());
        upload(tenant, scoped("""
                {"name": "instant", "trigger": {"event": "journal.transaction.posted"},
                 "steps": [{"id": "end", "type": "end"}]}""", marker));
    }

    @AfterEach
    void tearDown() {
        if (poller != null) {
            poller.stop();
        }
        if (node != null) {
            node.destroy();
        }
    }

    void startPoller(int workers, WorkSignal signal) throws InterruptedException {
        EngineProperties slow = new EngineProperties(true, NEVER, workers, props.lease(), props.maxStepsPerClaim(),
                props.maxAttempts(), props.initialBackoff(), props.maxBackoff(), true);
        node = new Engine(runtime, steps, slow, clock, signal);
        poller = new EngineConfig.Poller(node, slow);
        poller.start();
        Thread.sleep(300); // its first poll, which finds nothing of ours: from here on it waits
    }

    String status(UUID event) {
        return api().get("/api/v1/instances/" + instanceOf(tenant, event), tenant).body().get("status").asString();
    }

    @Test
    void anEventThatStartsAnInstanceWakesThePoller() throws InterruptedException {
        startPoller(2, contextSignal);
        UUID event = post(UUID.randomUUID(), 0, "GBP", marker);
        await().atMost(SOON).until(() -> status(event).equals("COMPLETED"));
    }

    @Test
    void aBacklogDrainsWithoutWaitingForTicks() throws InterruptedException {
        // A signal nobody else knows about: only the poller's own workers signal it.
        WorkSignal own = new WorkSignal();
        List<UUID> events = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            events.add(post(UUID.randomUUID(), 0, "GBP", marker));
        }
        startPoller(2, own); // first poll fills both workers; each one finishing polls again
        await().atMost(SOON).until(() -> events.stream().allMatch(e -> status(e).equals("COMPLETED")));
    }

    @Test
    void withoutABacklogAFinishedWorkerDoesNotPoll() throws InterruptedException {
        WorkSignal own = new WorkSignal();
        startPoller(4, own); // the first poll claims fewer than 4: not saturated
        UUID event = post(UUID.randomUUID(), 0, "GBP", marker);
        Thread.sleep(1500);
        assertThat(status(event)).as("nothing signalled this poller, and its tick is an hour away").isEqualTo("PENDING");
        own.signal();
        await().atMost(SOON).until(() -> status(event).equals("COMPLETED"));
    }

    @Test
    void aSignalIsKeptUntilSomeoneWaits() throws InterruptedException {
        WorkSignal s = new WorkSignal();
        s.signal();
        assertThat(s.await(Duration.ofSeconds(5))).isTrue();
        assertThat(s.await(Duration.ofMillis(50))).as("consumed").isFalse();
    }
}
