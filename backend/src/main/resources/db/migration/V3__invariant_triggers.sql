-- ---------------------------------------------------------------------------
-- Invariant 1: every journal transaction is balanced (sum debits = sum credits)
-- and has at least two entries. Checked at COMMIT via deferred constraint
-- triggers, so entries can be inserted one by one within a DB transaction.
-- ---------------------------------------------------------------------------
CREATE FUNCTION assert_transaction_balanced(tx_id UUID) RETURNS VOID
LANGUAGE plpgsql AS $$
DECLARE
    debits  NUMERIC;
    credits NUMERIC;
    n       INTEGER;
BEGIN
    SELECT COALESCE(SUM(amount_minor_units) FILTER (WHERE direction = 'DEBIT'), 0),
           COALESCE(SUM(amount_minor_units) FILTER (WHERE direction = 'CREDIT'), 0),
           COUNT(*)
      INTO debits, credits, n
      FROM ledger_entries
     WHERE transaction_id = tx_id;

    IF n < 2 THEN
        RAISE EXCEPTION 'journal transaction % has % entries; at least 2 required', tx_id, n
            USING ERRCODE = 'check_violation';
    END IF;
    IF debits <> credits THEN
        RAISE EXCEPTION 'journal transaction % is unbalanced: debits=% credits=%', tx_id, debits, credits
            USING ERRCODE = 'check_violation';
    END IF;
END;
$$;

CREATE FUNCTION trg_entry_balanced() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM assert_transaction_balanced(NEW.transaction_id);
    RETURN NULL;
END;
$$;

CREATE FUNCTION trg_transaction_has_entries() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM assert_transaction_balanced(NEW.id);
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER ledger_entries_balanced
    AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION trg_entry_balanced();

-- Catches a journal transaction committed with zero entries.
CREATE CONSTRAINT TRIGGER journal_transactions_has_entries
    AFTER INSERT ON journal_transactions
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION trg_transaction_has_entries();

-- ---------------------------------------------------------------------------
-- Invariant 2: ledger entries are append-only.
-- ---------------------------------------------------------------------------
CREATE FUNCTION trg_reject_mutation() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only: % rejected', TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'insufficient_privilege';
END;
$$;

CREATE TRIGGER ledger_entries_append_only
    BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION trg_reject_mutation();

CREATE TRIGGER ledger_entries_no_truncate
    BEFORE TRUNCATE ON ledger_entries
    FOR EACH STATEMENT EXECUTE FUNCTION trg_reject_mutation();

-- ---------------------------------------------------------------------------
-- Invariant 3: journal transactions are immutable except POSTED -> REVERSED.
-- ---------------------------------------------------------------------------
CREATE FUNCTION trg_journal_tx_guard() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'journal_transactions is append-only: DELETE rejected'
            USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id
       OR NEW.reference_code IS DISTINCT FROM OLD.reference_code
       OR NEW.description IS DISTINCT FROM OLD.description
       OR NEW.currency IS DISTINCT FROM OLD.currency
       OR NEW.reverses_transaction_id IS DISTINCT FROM OLD.reverses_transaction_id
       OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'journal_transactions: only status may change'
            USING ERRCODE = 'insufficient_privilege';
    END IF;
    IF NEW.status IS DISTINCT FROM OLD.status
       AND NOT (OLD.status = 'POSTED' AND NEW.status = 'REVERSED') THEN
        RAISE EXCEPTION 'journal_transactions: illegal status change % -> %', OLD.status, NEW.status
            USING ERRCODE = 'insufficient_privilege';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER journal_transactions_guard
    BEFORE UPDATE OR DELETE ON journal_transactions
    FOR EACH ROW EXECUTE FUNCTION trg_journal_tx_guard();

CREATE TRIGGER journal_transactions_no_truncate
    BEFORE TRUNCATE ON journal_transactions
    FOR EACH STATEMENT EXECUTE FUNCTION trg_reject_mutation();
