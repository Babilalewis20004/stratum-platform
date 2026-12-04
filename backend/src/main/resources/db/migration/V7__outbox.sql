-- Transactional outbox: domain events are inserted in the SAME DB transaction as the
-- state change that caused them, then relayed to a broker asynchronously. This gives
-- at-least-once delivery without dual writes; consumers de-duplicate on event_id.
CREATE TABLE outbox_events (
    id             BIGINT       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,  -- relay order
    event_id       UUID         NOT NULL UNIQUE,
    aggregate_type VARCHAR(50)  NOT NULL,
    aggregate_id   UUID         NOT NULL,
    event_type     VARCHAR(100) NOT NULL,
    payload        JSONB        NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at   TIMESTAMPTZ
);

CREATE INDEX outbox_events_unpublished_idx ON outbox_events (id) WHERE published_at IS NULL;
