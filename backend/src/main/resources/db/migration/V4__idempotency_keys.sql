-- Stored results of money-moving POSTs, keyed per client. A row is inserted in the SAME
-- DB transaction as the posting it guards, so the key and the ledger effect commit (or
-- roll back) together. A concurrent request with the same key blocks on the unique index
-- until the first transaction finishes, then replays its stored response.
CREATE TABLE idempotency_keys (
    client_id        VARCHAR(100) NOT NULL,
    idempotency_key  VARCHAR(255) NOT NULL,
    request_hash     CHAR(64)     NOT NULL,          -- SHA-256 of operation + canonical request
    response_status  SMALLINT,
    response_body    TEXT,
    transaction_id   UUID REFERENCES journal_transactions (id),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (client_id, idempotency_key)
);

CREATE INDEX idempotency_keys_created_at_idx ON idempotency_keys (created_at);
