-- Application users. Passwords are stored as Spring Security delegating hashes
-- (e.g. "{bcrypt}$2a$..."); roles are a comma-separated list without the ROLE_ prefix.
CREATE TABLE app_users (
    username      VARCHAR(100) PRIMARY KEY,
    password_hash VARCHAR(200) NOT NULL,
    roles         VARCHAR(200) NOT NULL CHECK (roles ~ '^(OPERATOR|RECONCILER|AUDITOR)(,(OPERATOR|RECONCILER|AUDITOR))*$'),
    enabled       BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);
