-- Week 4: paying labellers through the ledger.
--
-- A project may pay a fixed amount per annotation, from a funding account in the ledger. A payout
-- is one labeller's batch of not-yet-paid annotations: fixed when it is created, then sent to the
-- ledger as one transfer whose Idempotency-Key is the payout's id, and retried with that same key
-- until the ledger posts it. However often it is sent, it moves money once.
--
-- What the database guarantees:
--   * an annotation is in at most one payout (so it is paid at most once);
--   * a payout pays exactly the annotations it lists, all its labeller's own, in its project, at
--     the rate it records: amount = annotations x rate;
--   * a paid payout never changes, and nothing about what it pays ever changes.

ALTER TABLE labellers ADD COLUMN ledger_account_id UUID; -- where their pay goes; set by an operator

ALTER TABLE projects ADD COLUMN pay_per_annotation BIGINT CHECK (pay_per_annotation > 0); -- minor units
ALTER TABLE projects ADD COLUMN pay_currency CHAR(3) CHECK (pay_currency ~ '^[A-Z]{3}$');
ALTER TABLE projects ADD COLUMN funding_account_id UUID;
-- Labellers whose gold accuracy is confidently below this (the top of its 95% interval) are not paid.
ALTER TABLE projects ADD COLUMN min_gold_accuracy NUMERIC(4, 3) CHECK (min_gold_accuracy > 0 AND min_gold_accuracy <= 1);
ALTER TABLE projects ADD CHECK ((pay_per_annotation IS NULL) = (pay_currency IS NULL)
                                AND (pay_per_annotation IS NULL) = (funding_account_id IS NULL));

CREATE TABLE payouts (
    id                     UUID         PRIMARY KEY, -- also the ledger Idempotency-Key
    project_id             UUID         NOT NULL REFERENCES projects (id),
    labeller_id            UUID         NOT NULL REFERENCES labellers (id),
    annotations            INT          NOT NULL CHECK (annotations > 0),
    per_annotation         BIGINT       NOT NULL CHECK (per_annotation > 0),
    amount                 BIGINT       NOT NULL,
    currency               CHAR(3)      NOT NULL,
    debit_account_id       UUID         NOT NULL,
    credit_account_id      UUID         NOT NULL,
    status                 VARCHAR(10)  NOT NULL CHECK (status IN ('PENDING', 'PAID', 'FAILED')),
    attempts               INT          NOT NULL DEFAULT 0,
    ledger_transaction_id  UUID,
    failure                TEXT,
    created_by             VARCHAR(200) NOT NULL,
    created_at             TIMESTAMPTZ  NOT NULL,
    finished_at            TIMESTAMPTZ,
    CHECK (amount = annotations * per_annotation),
    CHECK ((status = 'PAID') = (ledger_transaction_id IS NOT NULL))
);
CREATE INDEX payouts_project_idx ON payouts (project_id, created_at);
CREATE INDEX payouts_labeller_idx ON payouts (labeller_id, created_at);

-- The primary key is the at-most-once rule: an annotation can be listed by one payout only.
CREATE TABLE payout_annotations (
    annotation_id  UUID  PRIMARY KEY REFERENCES annotations (id),
    payout_id      UUID  NOT NULL REFERENCES payouts (id)
);
CREATE INDEX payout_annotations_payout_idx ON payout_annotations (payout_id);

-- Checked at commit, whichever side was written: the payout, or (later, say) its list.
CREATE FUNCTION payout_check(payout UUID) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    p payouts%ROWTYPE;
    listed INT;
    foreign_ INT;
    marker TEXT := 'payout_check.p' || replace(payout::text, '-', '');
BEGIN
    -- Deferred checks all run at commit and see the same final rows, so once per payout per
    -- transaction is enough (a payout of n annotations would otherwise be counted n times).
    IF current_setting(marker, true) = 'done' THEN
        RETURN;
    END IF;
    PERFORM set_config(marker, 'done', true);
    SELECT * INTO p FROM payouts WHERE id = payout;
    SELECT count(*),
           count(*) FILTER (WHERE a.labeller_id <> p.labeller_id OR i.project_id <> p.project_id)
      INTO listed, foreign_
      FROM payout_annotations pa
      JOIN annotations a ON a.id = pa.annotation_id
      JOIN items i ON i.id = a.item_id
     WHERE pa.payout_id = payout;
    IF listed <> p.annotations THEN
        RAISE EXCEPTION 'payout % says % annotations but lists %', payout, p.annotations, listed
            USING ERRCODE = 'check_violation';
    END IF;
    IF foreign_ > 0 THEN
        RAISE EXCEPTION 'payout % lists % annotation(s) by someone else or from another project', payout, foreign_
            USING ERRCODE = 'check_violation';
    END IF;
END $$;

CREATE FUNCTION payouts_checked() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM payout_check(NEW.id);
    RETURN NULL;
END $$;

CREATE FUNCTION payout_annotations_checked() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM payout_check(NEW.payout_id);
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER payout_matches_its_annotations AFTER INSERT ON payouts
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION payouts_checked();
CREATE CONSTRAINT TRIGGER annotations_match_their_payout AFTER INSERT ON payout_annotations
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION payout_annotations_checked();

-- A paid payout is final; a pending or failed one only changes how its sending went.
CREATE FUNCTION payouts_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status = 'PAID' THEN
        RAISE EXCEPTION 'payout % is paid and cannot change', OLD.id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER payouts_guard BEFORE UPDATE ON payouts FOR EACH ROW EXECUTE FUNCTION payouts_guard();

GRANT UPDATE (ledger_account_id) ON labellers TO ${appuser};
GRANT SELECT, INSERT ON payouts, payout_annotations TO ${appuser};
GRANT UPDATE (status, attempts, ledger_transaction_id, failure, finished_at) ON payouts TO ${appuser};
