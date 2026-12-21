-- V4: backend services (route configurations) the gateway proxies to.

CREATE TABLE backend_services
(
    id                   UUID         NOT NULL DEFAULT gen_random_uuid(),
    name                 VARCHAR(100) NOT NULL,
    route_id             VARCHAR(64)  NOT NULL,
    path_prefix          VARCHAR(200) NOT NULL,
    target_uri           VARCHAR(500) NOT NULL,
    strip_prefix         SMALLINT     NOT NULL DEFAULT 0,
    connect_timeout_ms   INTEGER      NOT NULL DEFAULT 2000,
    response_timeout_ms  INTEGER      NOT NULL DEFAULT 5000,
    retry_enabled        BOOLEAN      NOT NULL DEFAULT TRUE,
    rate_limit_fail_mode VARCHAR(10)  NOT NULL DEFAULT 'OPEN',
    enabled              BOOLEAN      NOT NULL DEFAULT TRUE,
    version              BIGINT       NOT NULL DEFAULT 0,
    created_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT pk_backend_services PRIMARY KEY (id),
    CONSTRAINT uk_backend_services_name UNIQUE (name),
    CONSTRAINT uk_backend_services_route_id UNIQUE (route_id),
    CONSTRAINT uk_backend_services_path_prefix UNIQUE (path_prefix),
    CONSTRAINT ck_backend_services_name_not_blank CHECK (btrim(name) <> ''),
    -- Lower-case slug, 1-64 characters, usable as a Spring Cloud Gateway route id and in metric tags.
    CONSTRAINT ck_backend_services_route_id_format CHECK (route_id ~ '^[a-z0-9][a-z0-9-]{0,63}$'),
    -- One or more lower-case path segments without a trailing slash, e.g. /api/orders
    CONSTRAINT ck_backend_services_path_prefix_format CHECK (path_prefix ~ '^(/[a-z0-9][a-z0-9._-]*)+$'),
    -- Basic shape only; the full SSRF policy is applied by the application before saving and at connection time.
    CONSTRAINT ck_backend_services_target_uri_scheme CHECK (target_uri ~* '^https?://[^/?#[:space:]]+'),
    CONSTRAINT ck_backend_services_strip_prefix CHECK (strip_prefix BETWEEN 0 AND 10),
    CONSTRAINT ck_backend_services_connect_timeout CHECK (connect_timeout_ms BETWEEN 100 AND 30000),
    CONSTRAINT ck_backend_services_response_timeout CHECK (response_timeout_ms BETWEEN 100 AND 120000),
    CONSTRAINT ck_backend_services_fail_mode CHECK (rate_limit_fail_mode IN ('OPEN', 'CLOSED'))
);

COMMENT ON TABLE backend_services IS 'Backend services and their gateway route settings.';
COMMENT ON COLUMN backend_services.rate_limit_fail_mode IS 'OPEN: allow traffic when Redis is unavailable; CLOSED: reject with 503.';
