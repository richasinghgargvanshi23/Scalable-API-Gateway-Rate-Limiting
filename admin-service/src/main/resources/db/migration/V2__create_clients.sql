-- V2: API clients (consumers of the gateway).

CREATE TABLE clients
(
    id            UUID         NOT NULL DEFAULT gen_random_uuid(),
    name          VARCHAR(100) NOT NULL,
    description   VARCHAR(500),
    contact_email VARCHAR(254),
    status        VARCHAR(20)  NOT NULL DEFAULT 'ACTIVE',
    created_by    UUID,
    version       BIGINT       NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_clients PRIMARY KEY (id),
    CONSTRAINT ck_clients_name_not_blank CHECK (btrim(name) <> ''),
    CONSTRAINT ck_clients_status CHECK (status IN ('ACTIVE', 'SUSPENDED')),
    -- Deleting an administrator must not delete the clients they created.
    CONSTRAINT fk_clients_created_by FOREIGN KEY (created_by) REFERENCES admin_users (id) ON DELETE SET NULL
);

-- Client names are unique regardless of letter case ("Acme" and "acme" are the same client).
CREATE UNIQUE INDEX uk_clients_name_lower ON clients (lower(name));
-- Supports ON DELETE SET NULL when an administrator is deleted.
CREATE INDEX ix_clients_created_by ON clients (created_by);

COMMENT ON TABLE clients IS 'Consumers of the gateway; each client owns API keys and access grants.';
COMMENT ON COLUMN clients.version IS 'Optimistic locking version (JPA @Version).';
