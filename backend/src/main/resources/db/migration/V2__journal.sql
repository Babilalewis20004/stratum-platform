CREATE TABLE journal_transactions (
    id                      UUID         PRIMARY KEY,
    reference_code          VARCHAR(64)  NOT NULL,
    description             VARCHAR(500),
    currency                CHAR(3)      NOT NULL REFERENCES currencies (code),
    status                  VARCHAR(16)  NOT NULL CHECK (status IN ('POSTED', 'REVERSED')),
    reverses_transaction_id UUID         UNIQUE REFERENCES journal_transactions (id),
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT journal_tx_id_currency_uk UNIQUE (id, currency),
    CONSTRAINT journal_tx_not_self_reversing CHECK (reverses_transaction_id <> id)
);

CREATE TABLE ledger_entries (
    id                 UUID        PRIMARY KEY,
    transaction_id     UUID        NOT NULL,
    account_id         UUID        NOT NULL,
    currency           CHAR(3)     NOT NULL,
    direction          VARCHAR(6)  NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount_minor_units BIGINT      NOT NULL CHECK (amount_minor_units > 0),
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- Entry currency must equal both its account's and its transaction's currency.
    CONSTRAINT ledger_entries_account_fk
        FOREIGN KEY (account_id, currency) REFERENCES accounts (id, currency),
    CONSTRAINT ledger_entries_transaction_fk
        FOREIGN KEY (transaction_id, currency) REFERENCES journal_transactions (id, currency)
);

CREATE INDEX ledger_entries_transaction_idx ON ledger_entries (transaction_id);
-- Supports keyset-paginated audit trails per account.
CREATE INDEX ledger_entries_account_time_idx ON ledger_entries (account_id, created_at, id);
