-- Execution state. An instance is claimable when its status is PENDING, WAITING or RUNNING and
-- due_at has passed:
--   PENDING  ready to run its current step at due_at (now, or after a wait or a retry backoff)
--   WAITING  waiting for a signal (an approval decision); due_at is the timeout, or NULL for none
--   RUNNING  claimed by a worker until due_at (the lease). If the worker dies, the lease expires
--            and another worker claims it again. lease_token fences out the old worker.
ALTER TABLE workflow_instances
    ADD COLUMN due_at          TIMESTAMPTZ,
    ADD COLUMN step_entered_at TIMESTAMPTZ,
    ADD COLUMN attempts        INT          NOT NULL DEFAULT 0,
    ADD COLUMN last_error      VARCHAR(1000),
    ADD COLUMN lease_token     UUID,
    ADD COLUMN lease_owner     VARCHAR(100),
    ADD COLUMN completed_at    TIMESTAMPTZ;

UPDATE workflow_instances SET due_at = created_at, step_entered_at = created_at WHERE status = 'PENDING';

ALTER TABLE workflow_instances ADD CONSTRAINT workflow_instances_lease_check
    CHECK ((status = 'RUNNING') = (lease_token IS NOT NULL));

-- The workers' only query: what is due. Partial, so finished instances cost nothing.
CREATE INDEX workflow_instances_due_idx ON workflow_instances (due_at)
    WHERE status IN ('PENDING', 'WAITING', 'RUNNING');

-- One row per approval step reached. UNIQUE (instance_id, step_id): re-running the step after a
-- crash finds the existing task instead of creating a second one.
CREATE TABLE approvals (
    id           UUID         PRIMARY KEY,
    tenant_id    UUID         NOT NULL REFERENCES tenants (id),
    instance_id  UUID         NOT NULL REFERENCES workflow_instances (id),
    step_id      VARCHAR(63)  NOT NULL,
    assignee     VARCHAR(63),
    status       VARCHAR(10)  NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED', 'CANCELLED')),
    due_at       TIMESTAMPTZ,
    decided_by   VARCHAR(100),
    comment      VARCHAR(500),
    created_at   TIMESTAMPTZ  NOT NULL,
    decided_at   TIMESTAMPTZ,
    UNIQUE (instance_id, step_id),
    CHECK ((status = 'PENDING') = (decided_at IS NULL))
);

CREATE INDEX approvals_tenant_idx ON approvals (tenant_id, status, created_at DESC);

-- What happened to each instance, in order: the timeline the API and the portal show.
CREATE TABLE instance_history (
    id           BIGINT       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    instance_id  UUID         NOT NULL REFERENCES workflow_instances (id),
    step_id      VARCHAR(63),
    kind         VARCHAR(30)  NOT NULL,
    detail       VARCHAR(1000),
    at           TIMESTAMPTZ  NOT NULL
);

CREATE INDEX instance_history_instance_idx ON instance_history (instance_id, id);

CREATE TRIGGER instance_history_append_only
    BEFORE UPDATE OR DELETE ON instance_history
    FOR EACH ROW EXECUTE FUNCTION forbid_change();

-- Instances that existed before this migration get their first history line.
INSERT INTO instance_history (instance_id, step_id, kind, detail, at)
SELECT id, current_step, 'STARTED', 'started by event ' || event_id, created_at FROM workflow_instances;
