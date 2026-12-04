CREATE TABLE currencies (
    code                CHAR(3)  PRIMARY KEY CHECK (code ~ '^[A-Z]{3}$'),
    minor_unit_exponent SMALLINT NOT NULL CHECK (minor_unit_exponent BETWEEN 0 AND 4)
);

INSERT INTO currencies (code, minor_unit_exponent) VALUES
    ('GBP', 2), ('USD', 2), ('EUR', 2), ('JPY', 0);

CREATE TABLE accounts (
    id                  UUID         PRIMARY KEY,
    owner_name          VARCHAR(200) NOT NULL,
    account_type        VARCHAR(16)  NOT NULL
        CHECK (account_type IN ('ASSET', 'LIABILITY', 'EQUITY', 'REVENUE', 'EXPENSE')),
    currency            CHAR(3)      NOT NULL REFERENCES currencies (code),
    -- Cached balance in the account's normal-balance sign; always updated in the same
    -- DB transaction as the ledger_entries that justify it.
    balance_minor_units BIGINT       NOT NULL DEFAULT 0,
    allow_negative      BOOLEAN      NOT NULL DEFAULT FALSE,
    version             BIGINT       NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT accounts_non_negative CHECK (allow_negative OR balance_minor_units >= 0),
    -- Target for the composite FK that pins each entry's currency to its account's.
    CONSTRAINT accounts_id_currency_uk UNIQUE (id, currency)
);
