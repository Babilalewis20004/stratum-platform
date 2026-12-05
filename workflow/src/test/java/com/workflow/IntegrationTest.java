package com.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.workflow.db.DbScope;
import com.workflow.engine.Engine;
import com.zaxxer.hikari.HikariDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import com.workflow.event.EventIntake;
import com.workflow.event.LedgerEvent;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Base for integration tests: one Spring context for all of them (real Postgres and Kafka, a
 * stub ledger, a clock tests can move, and no background polling).
 */
@Import(TestcontainersConfiguration.class)
// Boot turns metrics exporters off in tests; the Prometheus endpoint is part of what is tested.
@org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class IntegrationTest {

    protected static final StubLedger ledger = new StubLedger();

    @DynamicPropertySource
    static void ledgerUrl(DynamicPropertyRegistry registry) {
        registry.add("workflow.ledger.base-url", ledger::url);
    }

    @Value("${local.server.port}")
    protected int port;
    /** The schema owner's view, past row-level security: for asserting on any tenant's rows. */
    protected JdbcClient jdbc;
    /** What the application's own connections see (row-level security applies). */
    @Autowired
    protected JdbcClient appJdbc;
    @Autowired
    protected MutableClock clock;
    @Autowired
    protected Engine engine;
    @Autowired
    protected EventIntake intake;

    protected final JsonMapper json = JsonMapper.builder().build();

    private static final java.util.Map<String, JdbcClient> OWNERS = new java.util.concurrent.ConcurrentHashMap<>();

    @Autowired
    void ownerJdbc(PostgreSQLContainer postgres) {
        this.jdbc = OWNERS.computeIfAbsent(postgres.getJdbcUrl(), url -> {
            HikariDataSource pool = new HikariDataSource();
            pool.setJdbcUrl(url);
            pool.setUsername(postgres.getUsername());
            pool.setPassword(postgres.getPassword());
            pool.setMaximumPoolSize(4);
            return JdbcClient.create(pool);
        });
    }

    protected Api api() {
        return new Api(port);
    }

    /** Feeds a journal.transaction.posted event straight to the intake (the Kafka path has its own tests). */
    protected UUID post(UUID transactionId, long amount, String currency) {
        return post(transactionId, amount, currency, null);
    }

    /**
     * {@code marker} goes in the payload's description; {@link #scoped} definitions only fire for
     * events carrying their marker, so tests sharing the database don't start each other's workflows.
     */
    protected UUID post(UUID transactionId, long amount, String currency, String marker) {
        UUID eventId = UUID.randomUUID();
        String payload = """
                {"id": "%s", "referenceCode": "T-%s", "currency": "%s", "status": "POSTED", "description": %s,
                 "entries": [{"accountId": "%s", "direction": "DEBIT", "amountMinorUnits": %d},
                             {"accountId": "%s", "direction": "CREDIT", "amountMinorUnits": %d}]}"""
                .formatted(transactionId, transactionId.toString().substring(0, 6), currency,
                        marker == null ? "null" : "\"" + marker + "\"", UUID.randomUUID(), amount, UUID.randomUUID(), amount);
        // As the Kafka listener does: an event may start instances for any tenant.
        DbScope.asSystem(() -> intake.accept(new LedgerEvent(eventId, "journal.transaction.posted", "JournalTransaction",
                transactionId, Instant.now(), json.readTree(payload)), "test", 0, 0));
        return eventId;
    }

    /** The tenant's instance started by an event. */
    protected UUID instanceOf(String apiKey, UUID eventId) {
        var items = api().get("/api/v1/instances?limit=100", apiKey).body().get("items");
        for (var i : items) {
            if (i.get("eventId").asString().equals(eventId.toString())) {
                return UUID.fromString(i.get("id").asString());
            }
        }
        throw new AssertionError("no instance for event " + eventId);
    }

    /** Adds "only events whose description is {@code marker}" to a definition's trigger. */
    protected static String scoped(String definition, String marker) {
        String plain = "\"trigger\": {\"event\": \"journal.transaction.posted\"}";
        if (!definition.contains(plain)) {
            throw new IllegalArgumentException("expected a plain journal.transaction.posted trigger");
        }
        return definition.replace(plain, "\"trigger\": {\"event\": \"journal.transaction.posted\", "
                + "\"when\": [{\"path\": \"/description\", \"op\": \"eq\", \"value\": \"" + marker + "\"}]}");
    }

    protected void upload(String apiKey, String definition) {
        Api.Response r = api().post("/api/v1/definitions", definition, apiKey);
        assertThat(r.status()).as(r.raw().body()).isEqualTo(201);
    }
}
