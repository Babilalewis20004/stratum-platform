package com.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.workflow.db.DbScope;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Row-level security: the database itself keeps tenants apart, whatever SQL the application
 * runs. Each test runs deliberately careless queries (no {@code where tenant_id = ?}) through
 * the application's own connections and checks that Postgres filters them.
 */
class TenancyIntegrationTest extends IntegrationTest {

    static final String REVIEW = """
            {"name": "rls-review",
             "trigger": {"event": "journal.transaction.posted"},
             "steps": [{"id": "review", "type": "approval", "on": {"approved": "done", "rejected": "done"}},
                       {"id": "done", "type": "end"}]}""";

    @Autowired
    TransactionTemplate tx;

    Api.Tenant a;
    Api.Tenant b;
    UUID instanceOfA;
    UUID instanceOfB;

    @BeforeEach
    void twoTenantsWithAnInstanceEach() {
        engine.runDue();
        Api api = api();
        String marker = "m-" + UUID.randomUUID();
        a = api.createTenant("rls-a-" + UUID.randomUUID());
        b = api.createTenant("rls-b-" + UUID.randomUUID());
        upload(a.apiKey(), scoped(REVIEW, marker));
        upload(b.apiKey(), scoped(REVIEW, marker));
        UUID event = post(UUID.randomUUID(), 0, "GBP", marker);
        instanceOfA = instanceOf(a.apiKey(), event);
        instanceOfB = instanceOf(b.apiKey(), event);
        engine.runDue(); // both reach their approval: history and approvals rows exist
    }

    @Test
    void theApplicationConnectsAsARoleRowLevelSecurityAppliesTo() {
        record Role(String name, boolean superuser, boolean bypassRls) {}
        Role role = DbScope.asSystem(() -> appJdbc.sql("""
                        select current_user as name, rolsuper as superuser, rolbypassrls as bypass_rls
                          from pg_roles where rolname = current_user""")
                .query(Role.class).single());
        assertThat(role).isEqualTo(new Role(TestcontainersConfiguration.APP_USER, false, false));
        assertThat(jdbc.sql("select count(*) from pg_tables where schemaname = 'public' and tablename <> 'flyway_schema_history'"
                        + " and not rowsecurity").query(Long.class).single())
                .as("every application table has row-level security").isZero();
    }

    @Test
    void aTenantScopeSeesOnlyThatTenantsRowsEvenWithoutAWhereClause() {
        DbScope.asTenant(a.id(), () -> {
            assertThat(appJdbc.sql("select distinct tenant_id from workflow_instances").query(UUID.class).list())
                    .containsExactly(a.id());
            assertThat(appJdbc.sql("select distinct tenant_id from approvals").query(UUID.class).list())
                    .containsExactly(a.id());
            assertThat(appJdbc.sql("select distinct tenant_id from workflow_definitions").query(UUID.class).list())
                    .containsExactly(a.id());
            assertThat(appJdbc.sql("select id from tenants").query(UUID.class).list()).containsExactly(a.id());
            // Tables without a tenant column follow their instance.
            assertThat(appJdbc.sql("select count(*) from instance_history where instance_id = ?").param(instanceOfB)
                    .query(Long.class).single()).isZero();
            assertThat(appJdbc.sql("select count(*) from instance_history where instance_id = ?").param(instanceOfA)
                    .query(Long.class).single()).isPositive();
            // Ledger events: only those that started one of the tenant's instances.
            assertThat(appJdbc.sql("""
                            select count(*) from inbox_events e
                             where not exists (select 1 from workflow_instances i where i.event_id = e.event_id)""")
                    .query(Long.class).single()).isZero();
        });
    }

    @Test
    void aTenantScopeCannotChangeOrCreateAnotherTenantsRows() {
        DbScope.asTenant(a.id(), () -> {
            int updated = appJdbc.sql("update workflow_instances set status = 'CANCELLED' where id = ?")
                    .param(instanceOfB).update();
            assertThat(updated).as("B's row is invisible, so nothing to update").isZero();

            assertThatThrownBy(() -> appJdbc.sql("""
                            insert into workflow_definitions (id, tenant_id, name, version, trigger_event, definition)
                            values (?, ?, 'planted', 1, 'journal.transaction.posted', '{}')""")
                    .params(UUID.randomUUID(), b.id()).update())
                    .isInstanceOf(DataAccessException.class)
                    .rootCause().hasMessageContaining("row-level security");
        });
        assertThat(jdbc.sql("select status from workflow_instances where id = ?").param(instanceOfB)
                .query(String.class).single()).isEqualTo("WAITING");
    }

    @Test
    void withNoScopeNothingIsVisibleAndNothingCanBeWritten() {
        assertThat(appJdbc.sql("select count(*) from workflow_instances").query(Long.class).single()).isZero();
        assertThat(appJdbc.sql("select count(*) from tenants").query(Long.class).single()).isZero();
        assertThatThrownBy(() -> appJdbc.sql("insert into tenants (id, name, api_key_hash) values (?, ?, ?)")
                .params(UUID.randomUUID(), "sneaky-" + UUID.randomUUID(), "x".repeat(64)).update())
                .rootCause().hasMessageContaining("row-level security");
        assertThat(jdbc.sql("select count(*) from workflow_instances").query(Long.class).single())
                .as("the rows are there; the application just can't see them unscoped").isPositive();
    }

    @Test
    void theApplicationRoleCanNeverDeleteEvenAsSystem() {
        assertThatThrownBy(() -> DbScope.asSystem(() -> appJdbc.sql("delete from workflow_instances where id = ?")
                .param(instanceOfA).update()))
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> DbScope.asSystem(() -> appJdbc.sql("update workflow_definitions set name = 'x' where tenant_id = ?")
                .param(a.id()).update()))
                .rootCause().hasMessageContaining("permission denied");
    }

    @Test
    void theScopeCannotChangeInsideATransaction() {
        assertThatThrownBy(() -> DbScope.asTenant(a.id(), () -> tx.executeWithoutResult(s ->
                DbScope.asTenant(b.id(), () -> appJdbc.sql("select 1").query(Integer.class).single()))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("inside a transaction");
    }

    @Test
    void theApiIsScopedToTheKeysTenant() {
        Api api = api();
        assertThat(api.get("/api/v1/instances/" + instanceOfB, a.apiKey()).status()).isEqualTo(404);
        assertThat(api.get("/api/v1/instances/" + instanceOfB + "/history", a.apiKey()).status()).isEqualTo(404);
        assertThat(api.send("POST", "/api/v1/instances/" + instanceOfB + "/cancel", null,
                "Authorization", "Bearer " + a.apiKey()).status()).isEqualTo(404);
        assertThat(api.get("/api/v1/instances/" + instanceOfB, b.apiKey()).status()).isEqualTo(200);
    }
}
