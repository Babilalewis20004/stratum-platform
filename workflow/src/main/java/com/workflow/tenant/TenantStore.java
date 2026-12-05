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

    public TenantStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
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

    public Optional<Tenant> findByApiKey(String key) {
        return jdbc.sql("select id, name, created_at from tenants where api_key_hash = ?")
                .param(ApiKeys.hash(key))
                .query(Tenant.class).optional();
    }
}
