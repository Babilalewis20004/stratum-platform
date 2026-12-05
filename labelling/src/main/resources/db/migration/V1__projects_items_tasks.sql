-- Week 1: labellers, projects with a fixed label schema, items, leased assignments and annotations.
--
-- The rules that make the labels trustworthy are enforced here, not only in the service:
--   * an item never gets more annotations than its project's overlap;
--   * a labeller annotates an item at most once (agreement statistics assume independent judgements);
--   * an annotation, once written, never changes: corrections are new data, not edits;
--   * the service connects as ${appuser}, which owns nothing and may not delete anything.

CREATE TABLE labellers (
    id            UUID         PRIMARY KEY,
    name          VARCHAR(100) NOT NULL UNIQUE,
    api_key_hash  CHAR(64)     NOT NULL UNIQUE, -- SHA-256 of the key; the key itself is shown once
    created_at    TIMESTAMPTZ  NOT NULL
);

-- The schema (kind and labels) is fixed when the project is created: changing the labels halfway
-- would make earlier annotations and later ones incomparable, and agreement meaningless.
CREATE TABLE projects (
    id            UUID         PRIMARY KEY,
    name          VARCHAR(100) NOT NULL UNIQUE,
    kind          VARCHAR(20)  NOT NULL CHECK (kind IN ('CLASSIFICATION', 'SPANS')),
    labels        JSONB        NOT NULL CHECK (jsonb_typeof(labels) = 'array' AND jsonb_array_length(labels) BETWEEN 2 AND 50),
    overlap       INT          NOT NULL CHECK (overlap BETWEEN 1 AND 10), -- independent annotations per item
    instructions  TEXT         CHECK (length(instructions) <= 10000),
    created_at    TIMESTAMPTZ  NOT NULL
);

CREATE TABLE items (
    id                 UUID         PRIMARY KEY,
    project_id         UUID         NOT NULL REFERENCES projects (id),
    external_id        VARCHAR(200) NOT NULL, -- the importer's own ID: importing a file twice adds nothing
    text               TEXT         NOT NULL CHECK (length(text) BETWEEN 1 AND 20000),
    annotation_count   INT          NOT NULL DEFAULT 0 CHECK (annotation_count >= 0),
    status             VARCHAR(10)  NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'COMPLETE')),
    created_at         TIMESTAMPTZ  NOT NULL,
    completed_at       TIMESTAMPTZ,
    UNIQUE (project_id, external_id)
);

-- Handing out work: the oldest open items of a project first.
CREATE INDEX items_open_idx ON items (project_id, created_at, id) WHERE status = 'OPEN';

-- One row per (item, labeller): the labeller's turn at that item.
--   LEASED     theirs until leased_until; nobody else gets that slot meanwhile
--   SUBMITTED  they annotated it
--   RELEASED   they skipped it: it is never offered to them again
--   EXPIRED    the lease ran out and the slot went to someone else; a late submission is refused
CREATE TABLE assignments (
    id            UUID         PRIMARY KEY,
    item_id       UUID         NOT NULL REFERENCES items (id),
    project_id    UUID         NOT NULL REFERENCES projects (id),
    labeller_id   UUID         NOT NULL REFERENCES labellers (id),
    status        VARCHAR(10)  NOT NULL CHECK (status IN ('LEASED', 'SUBMITTED', 'RELEASED', 'EXPIRED')),
    lease_token   UUID         NOT NULL, -- fences a submission to the lease it was made under
    leased_at     TIMESTAMPTZ  NOT NULL,
    leased_until  TIMESTAMPTZ  NOT NULL,
    finished_at   TIMESTAMPTZ,
    UNIQUE (item_id, labeller_id)
);

CREATE INDEX assignments_item_idx ON assignments (item_id) WHERE status IN ('LEASED', 'SUBMITTED');
-- "Do I already hold a task in this project?"
CREATE INDEX assignments_labeller_idx ON assignments (labeller_id, project_id) WHERE status = 'LEASED';

CREATE TABLE annotations (
    id             UUID         PRIMARY KEY,
    item_id        UUID         NOT NULL REFERENCES items (id),
    labeller_id    UUID         NOT NULL REFERENCES labellers (id),
    assignment_id  UUID         NOT NULL UNIQUE REFERENCES assignments (id),
    payload        JSONB        NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL,
    UNIQUE (item_id, labeller_id)
);

-- An item's annotations never exceed its project's overlap, whatever the application does.
-- Serialised per item by locking the item row, so two concurrent inserts can't both see room.
CREATE FUNCTION annotations_within_overlap() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    allowed INT;
    existing INT;
BEGIN
    SELECT p.overlap INTO allowed
      FROM items i JOIN projects p ON p.id = i.project_id
     WHERE i.id = NEW.item_id
       FOR NO KEY UPDATE OF i;
    SELECT count(*) INTO existing FROM annotations WHERE item_id = NEW.item_id;
    IF existing >= allowed THEN
        RAISE EXCEPTION 'item % already has its % annotation(s)', NEW.item_id, allowed
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER annotations_within_overlap BEFORE INSERT ON annotations
    FOR EACH ROW EXECUTE FUNCTION annotations_within_overlap();

-- Annotations are facts about what a person said: never edited, never deleted.
CREATE FUNCTION annotations_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'annotations cannot be changed or deleted' USING ERRCODE = 'restrict_violation';
END $$;

CREATE TRIGGER annotations_immutable BEFORE UPDATE OR DELETE ON annotations
    FOR EACH ROW EXECUTE FUNCTION annotations_immutable();

-- The service's own role: owns nothing, deletes nothing, and can't touch a project's schema
-- or an item's text once written.
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '${appuser}') THEN
        CREATE ROLE ${appuser} LOGIN PASSWORD '${apppassword}' NOSUPERUSER NOCREATEDB NOCREATEROLE;
    END IF;
END $$;

GRANT USAGE ON SCHEMA public TO ${appuser};
GRANT SELECT, INSERT ON labellers, projects, annotations TO ${appuser};
GRANT SELECT, INSERT, UPDATE ON assignments TO ${appuser};
GRANT SELECT, INSERT ON items TO ${appuser};
GRANT UPDATE (annotation_count, status, completed_at) ON items TO ${appuser};
