package com.workflow.tenant;

import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TenantStore {

    /** A new tenant and its API key, which is shown exactly once. */
    public record Created(Tenant tenant, String apiKey) {}

    public static class NameTakenException extends RuntimeException {
        public NameTakenException(String name) {
            super("A tenant named '" + name + "' already exists.");
        }
    }

    private final JdbcClient jdbc;
    private final java.time.Clock clock;

    public TenantStore(JdbcClient jdbc, java.time.Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Created create(String name) {
        String key = ApiKeys.generate();
        try {
            Tenant tenant = jdbc.sql("""
                            insert into tenants (id, name, api_key_hash) values (?, ?, ?)
                            returning id, name, created_at""")
                    .params(UUID.randomUUID(), name, ApiKeys.hash(key))
                    .query(Tenant.class).single();
            return new Created(tenant, key);
        } catch (DuplicateKeyException e) {
            throw new NameTakenException(name);
        }
    }

    /** A tenant as the operator sees it: its quota, and how much of it is in use right now. */
    public record Usage(UUID id, String name, int maxConcurrent, long running, long due, java.time.OffsetDateTime createdAt) {}

    /** Counted the way the engine counts: live leases, and instances due by the engine's clock. */
    private static final String USAGE = """
            select t.id, t.name, t.max_concurrent, t.created_at,
                   (select count(*) from workflow_instances i where i.tenant_id = t.id and i.status = 'RUNNING' and i.due_at > :now) as running,
                   (select count(*) from workflow_instances i where i.tenant_id = t.id
                       and i.status in ('PENDING', 'WAITING', 'RUNNING') and i.due_at <= :now) as due
              from tenants t""";

    public java.util.List<Usage> usage() {
        return jdbc.sql(USAGE + " order by t.name").param("now", now()).query(Usage.class).list();
    }

    public Usage usage(UUID id) {
        return jdbc.sql(USAGE + " where t.id = :id").param("now", now()).param("id", id).query(Usage.class).optional()
                .orElseThrow(() -> new java.util.NoSuchElementException("No tenant " + id + "."));
    }

    private java.time.OffsetDateTime now() {
        return com.workflow.engine.InstanceRuntime.ts(clock.instant());
    }

    /** Takes effect at the next claim; instances already running finish their step. */
    public Usage setMaxConcurrent(UUID id, int max) {
        if (jdbc.sql("update tenants set max_concurrent = ? where id = ?").params(max, id).update() == 0) {
            throw new java.util.NoSuchElementException("No tenant " + id + ".");
        }
        return usage(id);
    }

    public Optional<Tenant> findByApiKey(String key) {
        return jdbc.sql("select id, name, created_at from tenants where api_key_hash = ?")
                .param(ApiKeys.hash(key))
                .query(Tenant.class).optional();
    }
}
