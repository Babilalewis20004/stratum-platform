-- Week 3: per-tenant quotas, compensation (sagas), dead-letter replays, and row-level security.

-- Quotas. max_concurrent: how many of a tenant's instances may be running a step at once,
-- across every engine node. The claim enforces it exactly (see InstanceRuntime.claim).
ALTER TABLE tenants
    ADD COLUMN max_concurrent INT NOT NULL DEFAULT 10 CHECK (max_concurrent BETWEEN 1 AND 1000);

-- The claim's per-tenant scan: a tenant's due instances, oldest first.
CREATE INDEX workflow_instances_tenant_due_idx ON workflow_instances (tenant_id, due_at, id)
    WHERE status IN ('PENDING', 'WAITING', 'RUNNING');

-- Sagas. When an instance fails or is cancelled after steps with effects (ledger transfers),
-- it compensates: undoes them newest first, then ends as compensating_for says.
--   compensating_for  NULL while going forward; FAILED or CANCELLED while undoing
--   cancel_requested  a cancel that arrived while a worker was mid-step: honoured at its next
--                     checkpoint, so the step's effect is recorded (and undone), never lost
ALTER TABLE workflow_instances
    ADD COLUMN compensating_for VARCHAR(10) CHECK (compensating_for IN ('FAILED', 'CANCELLED')),
    ADD COLUMN cancel_requested BOOLEAN NOT NULL DEFAULT false;

-- One row per completed step that can be undone, written in the same checkpoint that records
-- the step as done: a step's effect is registered for compensation if and only if it counted.
CREATE TABLE compensations (
    id              BIGINT       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    instance_id     UUID         NOT NULL REFERENCES workflow_instances (id),
    step_id         VARCHAR(63)  NOT NULL,
    action          VARCHAR(30)  NOT NULL CHECK (action IN ('ledger.reverse')),
    transaction_id  UUID         NOT NULL,
    status          VARCHAR(10)  NOT NULL CHECK (status IN ('RECORDED', 'DONE')),
    created_at      TIMESTAMPTZ  NOT NULL,
    done_at         TIMESTAMPTZ,
    UNIQUE (instance_id, step_id),
    CHECK ((status = 'DONE') = (done_at IS NOT NULL))
);

-- Every replay of a dead-lettered record: a log, since an operator may replay one again.
CREATE TABLE dead_letter_replays (
    id                BIGINT       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    dlt_partition     INT          NOT NULL,
    dlt_offset        BIGINT       NOT NULL,
    event_id          UUID,
    to_topic          VARCHAR(249) NOT NULL,
    to_partition      INT          NOT NULL,
    to_offset         BIGINT       NOT NULL,
    replayed_at       TIMESTAMPTZ  NOT NULL
);

CREATE INDEX dead_letter_replays_record_idx ON dead_letter_replays (dlt_partition, dlt_offset);

-- Row-level security. The service connects as ${appuser}: not the tables' owner, not a superuser,
-- no BYPASSRLS, so every policy below applies to it. Each connection checkout sets either
--   workflow.tenant_id  the tenant a request authenticated as, or the instance being run
--   workflow.system     'on' for cross-tenant work: claiming, Kafka intake, operator endpoints
-- (see ScopedDataSource). With neither set, every policy hides every row and refuses every
-- write: forgetting to scope fails closed. This guards against application bugs (a query that
-- forgets "where tenant_id = ?"), as a second barrier behind the code's own tenant filters.
CREATE FUNCTION app_tenant() RETURNS uuid LANGUAGE sql STABLE AS
$$ SELECT nullif(current_setting('workflow.tenant_id', true), '')::uuid $$;

CREATE FUNCTION app_is_system() RETURNS boolean LANGUAGE sql STABLE AS
$$ SELECT coalesce(current_setting('workflow.system', true), '') = 'on' $$;

ALTER TABLE tenants ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON tenants
    USING (app_is_system() OR id = app_tenant());

ALTER TABLE workflow_definitions ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON workflow_definitions
    USING (app_is_system() OR tenant_id = app_tenant());

ALTER TABLE workflow_instances ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON workflow_instances
    USING (app_is_system() OR tenant_id = app_tenant());

ALTER TABLE approvals ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON approvals
    USING (app_is_system() OR tenant_id = app_tenant());

-- Tables without a tenant column belong to an instance: visible if the instance is (the
-- subquery is itself filtered by workflow_instances' policy).
ALTER TABLE instance_history ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON instance_history
    USING (app_is_system() OR EXISTS (SELECT 1 FROM workflow_instances i WHERE i.id = instance_history.instance_id));

ALTER TABLE compensations ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON compensations
    USING (app_is_system() OR EXISTS (SELECT 1 FROM workflow_instances i WHERE i.id = compensations.instance_id));

-- Ledger events are not tenant data, but a tenant sees only those that started its instances.
ALTER TABLE inbox_events ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON inbox_events
    USING (app_is_system() OR EXISTS (SELECT 1 FROM workflow_instances i WHERE i.event_id = inbox_events.event_id));

ALTER TABLE dead_letter_replays ENABLE ROW LEVEL SECURITY;
CREATE POLICY system_only ON dead_letter_replays USING (app_is_system());

DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '${appuser}') THEN
        CREATE ROLE ${appuser} LOGIN PASSWORD '${apppassword}' NOSUPERUSER NOBYPASSRLS NOCREATEDB NOCREATEROLE;
    END IF;
END $$;

-- Least privilege: nothing is ever deleted, history and definitions are never updated.
GRANT USAGE ON SCHEMA public TO ${appuser};
GRANT SELECT, INSERT, UPDATE ON tenants, workflow_instances, approvals, inbox_events, compensations TO ${appuser};
GRANT SELECT, INSERT ON workflow_definitions, instance_history, dead_letter_replays TO ${appuser};
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO ${appuser};
