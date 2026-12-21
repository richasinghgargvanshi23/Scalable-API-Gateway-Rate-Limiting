-- V3: API keys. Only an HMAC-SHA256 hash of each key is stored, never the key itself.

CREATE TABLE api_keys
(
    id           UUID         NOT NULL DEFAULT gen_random_uuid(),
    client_id    UUID         NOT NULL,
    name         VARCHAR(100) NOT NULL,
    key_prefix   VARCHAR(12)  NOT NULL,
    key_hash     VARCHAR(64)  NOT NULL,
    status       VARCHAR(20)  NOT NULL DEFAULT 'ACTIVE',
    expires_at   TIMESTAMPTZ,
    last_used_at TIMESTAMPTZ,
    revoked_at   TIMESTAMPTZ,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_api_keys PRIMARY KEY (id),
    -- The gateway authenticates by looking up this hash, so it must be unique and indexed.
    CONSTRAINT uk_api_keys_key_hash UNIQUE (key_hash),
    CONSTRAINT fk_api_keys_client FOREIGN KEY (client_id) REFERENCES clients (id) ON DELETE CASCADE,
    CONSTRAINT ck_api_keys_name_not_blank CHECK (btrim(name) <> ''),
    CONSTRAINT ck_api_keys_key_prefix_format CHECK (key_prefix ~ '^[A-Za-z0-9_-]{4,12}$'),
    -- Exactly 64 lower-case hex characters (VARCHAR + CHECK avoids CHAR padding semantics).
    CONSTRAINT ck_api_keys_key_hash_format CHECK (key_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_api_keys_status CHECK (status IN ('ACTIVE', 'REVOKED')),
    -- A key is REVOKED exactly when it has a revocation time.
    CONSTRAINT ck_api_keys_revocation_consistent CHECK ((status = 'REVOKED') = (revoked_at IS NOT NULL)),
    CONSTRAINT ck_api_keys_expiry_after_creation CHECK (expires_at IS NULL OR expires_at > created_at)
);

-- Lists a client's keys and supports ON DELETE CASCADE from clients.
CREATE INDEX ix_api_keys_client_id ON api_keys (client_id);

COMMENT ON TABLE api_keys IS 'API keys issued to clients; a client may hold several keys for zero-downtime rotation.';
COMMENT ON COLUMN api_keys.key_prefix IS 'Non-secret leading characters of the key, for display and support only.';
COMMENT ON COLUMN api_keys.key_hash IS 'Lower-case hex HMAC-SHA256(pepper, key). The pepper is a server secret, not stored here.';
COMMENT ON COLUMN api_keys.last_used_at IS 'Written by gateway-service (throttled); read-only for admin-service.';
