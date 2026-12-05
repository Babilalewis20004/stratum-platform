package com.workflow.instance;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class InstanceStore {

    public static final Set<String> STATUSES = Set.of("PENDING", "RUNNING", "WAITING", "COMPENSATING", "COMPLETED",
            "FAILED", "CANCELLED");

    public record Page(List<InstanceView> items, String nextCursor) {}

    /** COMPENSATING: stopping (failed or cancelled), undoing completed steps first. */
    private static final String STATUS = """
            case when i.compensating_for is not null and i.status in ('PENDING', 'RUNNING') then 'COMPENSATING'
                 else i.status end""";

    private static final String SELECT = """
            select i.id, d.name as definition_name, d.version as definition_version, %s as status, i.current_step,
                   i.event_id, e.event_type, e.aggregate_id,
                   case when i.status = 'RUNNING' then null else i.due_at end as due_at,
                   i.attempts, i.last_error, i.cancel_requested, i.created_at, i.updated_at, i.completed_at
              from workflow_instances i
              join workflow_definitions d on d.id = i.definition_id
              join inbox_events e on e.event_id = i.event_id
            """.formatted(STATUS);

    private final JdbcClient jdbc;

    public InstanceStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public InstanceView get(UUID tenantId, UUID id) {
        return jdbc.sql(SELECT + " where i.tenant_id = ? and i.id = ?")
                .params(tenantId, id).query(InstanceView.class).optional()
                .orElseThrow(() -> new NoSuchElementException("No workflow instance " + id + "."));
    }

    public List<InstanceView.HistoryEntry> history(UUID tenantId, UUID id) {
        get(tenantId, id); // 404 for another tenant's instance
        return jdbc.sql("select id, step_id, kind, detail, at from instance_history where instance_id = ? order by id")
                .param(id).query(InstanceView.HistoryEntry.class).list();
    }

    /** Newest first, keyset-paged on (created_at, id), so pages stay stable as new instances arrive. */
    public Page list(UUID tenantId, String status, UUID aggregateId, int limit, String cursor) {
        StringBuilder sql = new StringBuilder(SELECT).append(" where i.tenant_id = ?");
        List<Object> params = new ArrayList<>(List.of(tenantId));
        if (aggregateId != null) {
            sql.append(" and e.aggregate_id = ?");
            params.add(aggregateId);
        }
        if (status != null) {
            sql.append(" and (").append(STATUS).append(") = ?");
            params.add(status);
        }
        if (cursor != null) {
            Cursor c = Cursor.decode(cursor);
            sql.append(" and (i.created_at, i.id) < (?, ?)");
            params.add(c.createdAt());
            params.add(c.id());
        }
        sql.append(" order by i.created_at desc, i.id desc limit ?");
        params.add(limit + 1);
        List<InstanceView> rows = jdbc.sql(sql.toString()).params(params).query(InstanceView.class).list();
        if (rows.size() <= limit) {
            return new Page(rows, null);
        }
        InstanceView last = rows.get(limit - 1);
        return new Page(rows.subList(0, limit), new Cursor(last.createdAt(), last.id()).encode());
    }

    record Cursor(OffsetDateTime createdAt, UUID id) {
        String encode() {
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString((createdAt + "|" + id).getBytes(StandardCharsets.UTF_8));
        }

        static Cursor decode(String s) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(s), StandardCharsets.UTF_8).split("\\|");
                return new Cursor(OffsetDateTime.parse(parts[0]), UUID.fromString(parts[1]));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("Invalid cursor.");
            }
        }
    }
}
