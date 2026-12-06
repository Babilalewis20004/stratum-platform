package com.labelling;

import com.zaxxer.hikari.HikariDataSource;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Base for integration tests: one Spring context for all of them, real Postgres, a stub ledger, a clock tests can move. */
@Import(TestcontainersConfiguration.class)
// Boot turns metric exporters off in tests; the Prometheus endpoint is part of what is tested.
@org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class IntegrationTest {

    private static final Map<String, JdbcClient> OWNERS = new ConcurrentHashMap<>();
    protected static final StubLedger ledger = new StubLedger();

    @org.springframework.test.context.DynamicPropertySource
    static void ledgerUrl(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("labelling.ledger.base-url", ledger::url);
    }

    @Value("${local.server.port}")
    protected int port;
    @Autowired
    protected MutableClock clock;
    /** The service's own connection (the restricted labelling_app role). */
    @Autowired
    protected JdbcClient appJdbc;
    /** The schema owner, for setting up and inspecting what the service can't. */
    protected JdbcClient jdbc;
    protected Api api;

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
        this.api = new Api(port);
    }

    protected static String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /** n items with externalIds x0..x(n-1) and the given texts, as JSON Lines. */
    protected static String jsonl(int n, String text) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append("{\"externalId\": \"x").append(i).append("\", \"text\": \"").append(text).append(' ').append(i).append("\"}\n");
        }
        return sb.toString();
    }
}
