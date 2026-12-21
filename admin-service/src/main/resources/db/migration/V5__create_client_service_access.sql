-- V5: which clients may call which backend services (many-to-many junction table).

CREATE TABLE client_service_access
(
    client_id  UUID        NOT NULL,
    service_id UUID        NOT NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    granted_by UUID,

    -- Composite primary key: a grant exists at most once per (client, service).
    CONSTRAINT pk_client_service_access PRIMARY KEY (client_id, service_id),
    CONSTRAINT fk_client_service_access_client FOREIGN KEY (client_id) REFERENCES clients (id) ON DELETE CASCADE,
    CONSTRAINT fk_client_service_access_service FOREIGN KEY (service_id) REFERENCES backend_services (id) ON DELETE CASCADE,
    CONSTRAINT fk_client_service_access_granted_by FOREIGN KEY (granted_by) REFERENCES admin_users (id) ON DELETE SET NULL
);

-- The primary key index serves lookups by client_id; these serve lookups by service and FK actions.
CREATE INDEX ix_client_service_access_service_id ON client_service_access (service_id);
CREATE INDEX ix_client_service_access_granted_by ON client_service_access (granted_by);

COMMENT ON TABLE client_service_access IS 'Authorization grants: a client may only call services listed here.';
