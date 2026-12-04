-- ---------------------------------------------------------------------------
-- External settlements (what the bank says happened) and their reconciliation
-- against journal transactions (what our ledger says happened).
-- ---------------------------------------------------------------------------

CREATE TABLE settlement_imports (
    id             UUID         PRIMARY KEY,
    source         VARCHAR(50)  NOT NULL CHECK (source ~ '^[A-Z0-9_]{1,50}$'),
    channel        VARCHAR(10)  NOT NULL CHECK (channel IN ('CSV', 'WEBHOOK')),
    file_name      VARCHAR(255),
    imported_by    VARCHAR(100) NOT NULL,
    total_rows     INTEGER      NOT NULL DEFAULT 0,
    accepted_rows  INTEGER      NOT NULL DEFAULT 0,
    duplicate_rows INTEGER      NOT NULL DEFAULT 0,
    rejected_rows  INTEGER      NOT NULL DEFAULT 0,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE settlement_import_errors (
    import_id  UUID         NOT NULL REFERENCES settlement_imports (id),
    row_number INTEGER      NOT NULL,
    message    VARCHAR(500) NOT NULL,
    PRIMARY KEY (import_id, row_number)
);

CREATE TABLE external_settlements (
    id                       UUID         PRIMARY KEY,
    import_id                UUID         NOT NULL REFERENCES settlement_imports (id),
    source                   VARCHAR(50)  NOT NULL,
    external_reference       VARCHAR(100) NOT NULL,
    ledger_reference         VARCHAR(64),             -- our reference_code, if the bank echoes it
    currency                 CHAR(3)      NOT NULL REFERENCES currencies (code),
    amount_minor_units       BIGINT       NOT NULL CHECK (amount_minor_units > 0),
    settlement_date          DATE         NOT NULL,
    status                   VARCHAR(16)  NOT NULL
        CHECK (status IN ('UNMATCHED', 'MATCHED', 'DISCREPANCY', 'WRITTEN_OFF')),
    discrepancy_reason       VARCHAR(32)
        CHECK (discrepancy_reason IN ('AMOUNT_MISMATCH', 'CURRENCY_MISMATCH', 'TRANSACTION_REVERSED',
                                      'ALREADY_MATCHED', 'AMBIGUOUS')),
    match_method             VARCHAR(16)  CHECK (match_method IN ('REFERENCE', 'AMOUNT_DATE', 'MANUAL')),
    -- UNIQUE: one ledger transaction can be matched by at most one settlement.
    matched_transaction_id   UUID         UNIQUE REFERENCES journal_transactions (id),
    candidate_transaction_id UUID         REFERENCES journal_transactions (id),
    resolution_note          VARCHAR(500),
    resolved_by              VARCHAR(100),
    resolved_at              TIMESTAMPTZ,
    version                  BIGINT       NOT NULL DEFAULT 0,
    created_at               TIMESTAMPTZ  NOT NULL DEFAULT now(),
    -- Re-uploading the same file or a re-delivered webhook is harmless.
    CONSTRAINT external_settlements_source_ref_uk UNIQUE (source, external_reference),
    -- Status and its supporting columns must agree.
    CONSTRAINT settlement_matched_has_txn CHECK ((status = 'MATCHED') = (matched_transaction_id IS NOT NULL)),
    CONSTRAINT settlement_matched_has_method CHECK ((status = 'MATCHED') = (match_method IS NOT NULL)),
    CONSTRAINT settlement_discrepancy_has_reason CHECK ((status = 'DISCREPANCY') = (discrepancy_reason IS NOT NULL)),
    CONSTRAINT settlement_written_off_is_resolved CHECK (
        status <> 'WRITTEN_OFF' OR (resolution_note IS NOT NULL AND resolved_by IS NOT NULL AND resolved_at IS NOT NULL))
);

CREATE INDEX external_settlements_queue_idx ON external_settlements (status, created_at, id);
CREATE INDEX external_settlements_ledger_ref_idx ON external_settlements (ledger_reference);

-- Support the matching engine's lookups into the ledger.
CREATE INDEX journal_transactions_reference_idx ON journal_transactions (reference_code);
CREATE INDEX journal_transactions_currency_time_idx ON journal_transactions (currency, created_at);

-- Append-only audit trail of everything that happens to a settlement.
CREATE TABLE reconciliation_events (
    id            UUID          PRIMARY KEY,
    settlement_id UUID          NOT NULL REFERENCES external_settlements (id),
    event_type    VARCHAR(32)   NOT NULL,
    actor         VARCHAR(100)  NOT NULL,
    detail        VARCHAR(1000),
    created_at    TIMESTAMPTZ   NOT NULL DEFAULT now()
);

CREATE INDEX reconciliation_events_settlement_idx ON reconciliation_events (settlement_id, created_at);

CREATE TRIGGER reconciliation_events_append_only
    BEFORE UPDATE OR DELETE ON reconciliation_events
    FOR EACH ROW EXECUTE FUNCTION trg_reject_mutation();
