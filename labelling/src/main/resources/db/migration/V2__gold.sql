-- Week 2: gold questions, items whose correct answer is known, to measure each labeller.
--
--   * An item's gold answer is fixed at import: the service's role may insert it, never change it.
--   * Gold items are mixed into each labeller's work (one in every gold_every tasks) and look
--     exactly like any other task. Every labeller may answer each of them once, so they have no
--     overlap limit, never become COMPLETE, and aren't part of agreement or the results.

ALTER TABLE projects ADD COLUMN gold_every INT NOT NULL DEFAULT 10 CHECK (gold_every BETWEEN 2 AND 100);

ALTER TABLE items ADD COLUMN gold JSONB CHECK (gold IS NULL OR jsonb_typeof(gold) = 'object');

-- Ordinary work only: the hand-out query skips gold items.
DROP INDEX items_open_idx;
CREATE INDEX items_open_idx ON items (project_id, created_at, id) WHERE status = 'OPEN' AND gold IS NULL;
CREATE INDEX items_gold_idx ON items (project_id) WHERE gold IS NOT NULL;
-- "Is a gold question due?" counts a labeller's submissions in the project on every request.
CREATE INDEX assignments_done_idx ON assignments (labeller_id, project_id) WHERE status = 'SUBMITTED';

-- The overlap limit applies to ordinary items; a gold item takes one answer from each labeller
-- (UNIQUE (item_id, labeller_id) still holds).
CREATE OR REPLACE FUNCTION annotations_within_overlap() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    allowed INT;
    is_gold BOOLEAN;
    existing INT;
BEGIN
    SELECT p.overlap, i.gold IS NOT NULL INTO allowed, is_gold
      FROM items i JOIN projects p ON p.id = i.project_id
     WHERE i.id = NEW.item_id
       FOR NO KEY UPDATE OF i;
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
