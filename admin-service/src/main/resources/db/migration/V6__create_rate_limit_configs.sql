-- V6: Token Bucket rate-limit policies.
-- Scope: (client, service) | (client, any service) | (any client, service). The global default is configuration.
-- Upper bounds keep the gateway's fixed-point Lua arithmetic below 2^53 (see docs/architecture.md section 5.4).

CREATE TABLE rate_limit_configs
(
    id                       UUID        NOT NULL DEFAULT gen_random_uuid(),
    client_id                UUID,
    service_id               UUID,
    burst_capacity           INTEGER     NOT NULL,
    replenish_tokens         INTEGER     NOT NULL,
    replenish_period_seconds INTEGER     NOT NULL,
    enabled                  BOOLEAN     NOT NULL DEFAULT TRUE,
    version                  BIGINT      NOT NULL DEFAULT 0,
    created_at               TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at               TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_rate_limit_configs PRIMARY KEY (id),
    -- NULLS NOT DISTINCT (PostgreSQL 15+): (client, NULL) may exist only once, unlike a plain UNIQUE.
    CONSTRAINT uk_rate_limit_configs_scope UNIQUE NULLS NOT DISTINCT (client_id, service_id),
    CONSTRAINT fk_rate_limit_configs_client FOREIGN KEY (client_id) REFERENCES clients (id) ON DELETE CASCADE,
    CONSTRAINT fk_rate_limit_configs_service FOREIGN KEY (service_id) REFERENCES backend_services (id) ON DELETE CASCADE,
    CONSTRAINT ck_rate_limit_configs_scope_present CHECK (client_id IS NOT NULL OR service_id IS NOT NULL),
    CONSTRAINT ck_rate_limit_configs_burst_capacity CHECK (burst_capacity BETWEEN 1 AND 100000),
    CONSTRAINT ck_rate_limit_configs_replenish_tokens CHECK (replenish_tokens BETWEEN 1 AND 100000),
    CONSTRAINT ck_rate_limit_configs_replenish_period CHECK (replenish_period_seconds BETWEEN 1 AND 3600)
);

-- The unique scope index serves lookups that start with client_id; this one serves service_id and FK cascades.
CREATE INDEX ix_rate_limit_configs_service_id ON rate_limit_configs (service_id);

COMMENT ON TABLE rate_limit_configs IS 'Token Bucket policies: capacity C, refill of replenish_tokens per replenish_period_seconds.';
