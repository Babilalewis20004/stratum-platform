-- Tenants: each one owns its workflow definitions and instances. The API key itself is never
-- stored, only its SHA-256 (a 256-bit random key needs no slow hash: it can't be guessed).
CREATE TABLE tenants (
    id            UUID        PRIMARY KEY,
    name          VARCHAR(100) NOT NULL UNIQUE,
    api_key_hash  CHAR(64)    NOT NULL UNIQUE,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Workflow definitions are immutable versions: uploading a definition with an existing name adds
-- version n+1. The newest version handles new events; instances keep the version they started on.
CREATE TABLE workflow_definitions (
    id             UUID         PRIMARY KEY,
    tenant_id      UUID         NOT NULL REFERENCES tenants (id),
    name           VARCHAR(63)  NOT NULL,
    version        INT          NOT NULL CHECK (version > 0),
    trigger_event  VARCHAR(100) NOT NULL,
    definition     JSONB        NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, name, version)
);

-- Finding the newest version of every definition triggered by an event type.
CREATE INDEX workflow_definitions_trigger_idx ON workflow_definitions (trigger_event, tenant_id, name, version DESC);

CREATE FUNCTION forbid_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only: % is not allowed', TG_TABLE_NAME, TG_OP;
END $$;

CREATE TRIGGER workflow_definitions_immutable
    BEFORE UPDATE OR DELETE ON workflow_definitions
    FOR EACH ROW EXECUTE FUNCTION forbid_change();

-- The inbox: every ledger event the engine has accepted, keyed by the ledger's event ID. Kafka
-- delivers at least once; inserting here in the same transaction as the instances an event
-- creates makes a redelivered event a no-op, so its effects happen exactly once.
CREATE TABLE inbox_events (
    event_id        UUID         PRIMARY KEY,
    event_type      VARCHAR(100) NOT NULL,
    aggregate_type  VARCHAR(50)  NOT NULL,
    aggregate_id    UUID         NOT NULL,
    occurred_at     TIMESTAMPTZ  NOT NULL,
    payload         JSONB        NOT NULL,
    -- Where it was read from, for tracing a problem back to the topic.
    topic           VARCHAR(249) NOT NULL,
    kafka_partition INT          NOT NULL,
    kafka_offset    BIGINT       NOT NULL,
    received_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    instances_started INT        NOT NULL
);

CREATE INDEX inbox_events_aggregate_idx ON inbox_events (aggregate_id);

-- A run of one workflow definition, started by one event. UNIQUE (definition_id, event_id) is
-- the second line of defence: even if the inbox check were bypassed, one event can start a
-- given definition at most once.
CREATE TABLE workflow_instances (
    id             UUID         PRIMARY KEY,
    tenant_id      UUID         NOT NULL REFERENCES tenants (id),
    definition_id  UUID         NOT NULL REFERENCES workflow_definitions (id),
    event_id       UUID         NOT NULL REFERENCES inbox_events (event_id),
    status         VARCHAR(20)  NOT NULL CHECK (status IN ('PENDING', 'RUNNING', 'WAITING', 'COMPLETED', 'FAILED', 'CANCELLED')),
    current_step   VARCHAR(63),
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (definition_id, event_id)
);

-- Listing a tenant's instances newest first (keyset pagination on created_at, id).
CREATE INDEX workflow_instances_tenant_idx ON workflow_instances (tenant_id, created_at DESC, id DESC);
CREATE INDEX workflow_instances_event_idx ON workflow_instances (event_id);
