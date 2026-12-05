package com.workflow.definition;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/** Every query takes the tenant: one tenant can never read or change another's definitions. */
@Repository
public class DefinitionStore {

    public static class ConcurrentVersionException extends RuntimeException {
        public ConcurrentVersionException(String name) {
            super("Another version of '" + name + "' was saved at the same moment. Retry.");
        }
    }

    private static final String COLUMNS = "id, tenant_id, name, version, created_at, definition::text as definition";

    private final JdbcClient jdbc;
    private final DefinitionJson json;
    private final RowMapper<StoredDefinition> rows;

    public DefinitionStore(JdbcClient jdbc, DefinitionJson json) {
        this.jdbc = jdbc;
        this.json = json;
        this.rows = this::map;
    }

    /** Saves as the next version of its name (1 for a new name). */
    public StoredDefinition save(UUID tenantId, WorkflowDefinition d) {
        try {
            return jdbc.sql("""
                            insert into workflow_definitions (id, tenant_id, name, version, trigger_event, definition)
                            select ?, ?, ?, coalesce(max(version), 0) + 1, ?, cast(? as jsonb)
                              from workflow_definitions where tenant_id = ? and name = ?
                            returning %s""".formatted(COLUMNS))
                    .params(UUID.randomUUID(), tenantId, d.name(), d.trigger().event(), json.write(d), tenantId, d.name())
                    .query(rows).single();
        } catch (DuplicateKeyException e) {
            throw new ConcurrentVersionException(d.name());
        }
    }

    /** The newest version of each of the tenant's definitions. */
    public List<StoredDefinition> latest(UUID tenantId) {
        return jdbc.sql("select distinct on (name) " + COLUMNS
                        + " from workflow_definitions where tenant_id = ? order by name, version desc")
                .param(tenantId).query(rows).list();
    }

    public List<StoredDefinition> versions(UUID tenantId, String name) {
        List<StoredDefinition> all = jdbc.sql("select " + COLUMNS
                        + " from workflow_definitions where tenant_id = ? and name = ? order by version desc")
                .params(tenantId, name).query(rows).list();
        if (all.isEmpty()) {
            throw new NoSuchElementException("No workflow definition named '" + name + "'.");
        }
        return all;
    }

    public StoredDefinition get(UUID tenantId, String name, int version) {
        return jdbc.sql("select " + COLUMNS + " from workflow_definitions where tenant_id = ? and name = ? and version = ?")
                .params(tenantId, name, version).query(rows).optional()
                .orElseThrow(() -> new NoSuchElementException("No version " + version + " of '" + name + "'."));
    }

    /**
     * Across all tenants: the definitions an event of this type should start. Only each name's
     * newest version counts, so an older version that listened for this event but was replaced
     * by one listening for another no longer fires.
     */
    public List<StoredDefinition> triggeredBy(String eventType) {
        return jdbc.sql("""
                        select * from (
                            select distinct on (tenant_id, name) %s, trigger_event
                              from workflow_definitions
                             where (tenant_id, name) in (select tenant_id, name from workflow_definitions where trigger_event = ?)
                             order by tenant_id, name, version desc) newest
                         where trigger_event = ?""".formatted(COLUMNS))
                .params(eventType, eventType).query(rows).list();
    }

    private StoredDefinition map(ResultSet rs, int n) throws SQLException {
        return new StoredDefinition(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
                rs.getString("name"), rs.getInt("version"), rs.getObject("created_at", OffsetDateTime.class),
                json.read(rs.getString("definition")));
    }
}
