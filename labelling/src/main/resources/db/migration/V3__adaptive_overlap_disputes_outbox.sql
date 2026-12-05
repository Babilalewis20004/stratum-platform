-- Week 3: adaptive overlap, disputes and their resolution, and an outbox for events.
--
-- Adaptive overlap: an item starts needing the project's overlap of annotations. When it has
-- them and its labellers agree too little (the most popular answer has less than min_agreement
-- of the votes), it needs one more, up to max_overlap. If they still agree too little at
-- max_overlap, the item is DISPUTED: an event goes to the workflow engine, and an operator
-- records the final answer (its resolution).

ALTER TABLE projects ADD COLUMN max_overlap INT;
UPDATE projects SET max_overlap = overlap;
ALTER TABLE projects ALTER COLUMN max_overlap SET NOT NULL;
ALTER TABLE projects ADD CHECK (max_overlap BETWEEN overlap AND 10);
-- null: no adaptive overlap and no disputes (every item is done at its overlap)
ALTER TABLE projects ADD COLUMN min_agreement NUMERIC(4, 3) CHECK (min_agreement > 0.5 AND min_agreement <= 1);
ALTER TABLE projects ADD CHECK (max_overlap = overlap OR min_agreement IS NOT NULL);

ALTER TABLE items ADD COLUMN required_annotations INT;
UPDATE items i SET required_annotations = p.overlap FROM projects p WHERE p.id = i.project_id;
ALTER TABLE items ALTER COLUMN required_annotations SET NOT NULL;
ALTER TABLE items ADD CHECK (required_annotations >= 1);

ALTER TABLE items DROP CONSTRAINT items_status_check;
ALTER TABLE items ADD CONSTRAINT items_status_check CHECK (status IN ('OPEN', 'COMPLETE', 'DISPUTED'));
ALTER TABLE items ADD COLUMN resolution  JSONB CHECK (resolution IS NULL OR jsonb_typeof(resolution) = 'object');
ALTER TABLE items ADD COLUMN resolved_by VARCHAR(200);
ALTER TABLE items ADD COLUMN resolved_at TIMESTAMPTZ;
ALTER TABLE items ADD CHECK ((resolution IS NULL) = (resolved_by IS NULL) AND (resolution IS NULL) = (resolved_at IS NULL));

-- The overlap limit is now the item's own requirement, which adaptive overlap may raise.
CREATE OR REPLACE FUNCTION annotations_within_overlap() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    allowed INT;
    is_gold BOOLEAN;
    existing INT;
BEGIN
    SELECT i.required_annotations, i.gold IS NOT NULL INTO allowed, is_gold
      FROM items i
     WHERE i.id = NEW.item_id
       FOR NO KEY UPDATE;
    IF is_gold THEN
        RETURN NEW;
    END IF;
    SELECT count(*) INTO existing FROM annotations WHERE item_id = NEW.item_id;
    IF existing >= allowed THEN
        RAISE EXCEPTION 'item % already has its % annotation(s)', NEW.item_id, allowed
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

-- What may change on an item, whatever the service does:
--   * its requirement only grows, one at a time, never past the project's max_overlap;
--   * only a DISPUTED item gets a resolution, and only once.
CREATE FUNCTION items_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    ceiling INT;
BEGIN
    IF NEW.required_annotations <> OLD.required_annotations THEN
        SELECT max_overlap INTO ceiling FROM projects WHERE id = NEW.project_id;
        IF NEW.required_annotations <> OLD.required_annotations + 1 OR NEW.required_annotations > ceiling THEN
            RAISE EXCEPTION 'item % may need one more annotation at a time, up to %, not % (was %)',
                NEW.id, ceiling, NEW.required_annotations, OLD.required_annotations USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    IF NEW.resolution IS DISTINCT FROM OLD.resolution THEN
        IF OLD.resolution IS NOT NULL THEN
            RAISE EXCEPTION 'item % is already resolved', NEW.id USING ERRCODE = 'check_violation';
        END IF;
        IF OLD.status <> 'DISPUTED' THEN
            RAISE EXCEPTION 'only a disputed item can be resolved' USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER items_guard BEFORE UPDATE ON items FOR EACH ROW EXECUTE FUNCTION items_guard();

-- Events for other services, written in the same transaction as the change they describe and
-- published by a relay afterwards: an event is sent if and only if its change committed.
CREATE TABLE outbox_events (
    id              BIGINT       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id        UUID         NOT NULL UNIQUE,
    event_type      VARCHAR(100) NOT NULL,
    aggregate_type  VARCHAR(50)  NOT NULL,
    aggregate_id    UUID         NOT NULL,
    payload         JSONB        NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL,
    published_at    TIMESTAMPTZ
);
CREATE INDEX outbox_unpublished_idx ON outbox_events (id) WHERE published_at IS NULL;

GRANT UPDATE (required_annotations, resolution, resolved_by, resolved_at) ON items TO ${appuser};
GRANT SELECT, INSERT ON outbox_events TO ${appuser};
GRANT UPDATE (published_at) ON outbox_events TO ${appuser};
