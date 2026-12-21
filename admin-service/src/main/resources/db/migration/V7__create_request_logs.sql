-- V7: request analytics. Append-only, high volume, written in batches by gateway-service.
-- No foreign keys by design: logs are historical facts that must survive deletion of clients/services,
-- foreign-key checks would slow the highest-volume insert path, and they complicate future partitioning.

CREATE TABLE request_logs
(
    id                  BIGINT GENERATED ALWAYS AS IDENTITY,
    request_id          UUID          NOT NULL,
    client_id           UUID,
    api_key_id          UUID,
    service_id          UUID,
    route_id            VARCHAR(64),
    method              VARCHAR(10)   NOT NULL,
    path                VARCHAR(2048) NOT NULL,
    status_code         SMALLINT      NOT NULL,
    outcome             VARCHAR(32)   NOT NULL,
    latency_ms          INTEGER       NOT NULL,
    rate_limit_degraded BOOLEAN       NOT NULL DEFAULT FALSE,
    client_ip           INET,
    gateway_instance    VARCHAR(64)   NOT NULL,
    created_at          TIMESTAMPTZ   NOT NULL DEFAULT now(),

    CONSTRAINT pk_request_logs PRIMARY KEY (id),
    CONSTRAINT ck_request_logs_method_format CHECK (method ~ '^[A-Z]{1,10}$'),
    CONSTRAINT ck_request_logs_path_not_empty CHECK (path <> ''),
    CONSTRAINT ck_request_logs_status_code CHECK (status_code BETWEEN 100 AND 599),
    CONSTRAINT ck_request_logs_latency CHECK (latency_ms >= 0),
    CONSTRAINT ck_request_logs_outcome CHECK (outcome IN (
        'SUCCESS', 'UPSTREAM_CLIENT_ERROR', 'UPSTREAM_ERROR',
        'AUTH_MISSING', 'AUTH_INVALID', 'CLIENT_SUSPENDED', 'AUTH_THROTTLED',
        'FORBIDDEN_SERVICE', 'ROUTE_NOT_FOUND',
        'RATE_LIMITED', 'RATE_LIMIT_UNAVAILABLE',
        'UPSTREAM_TIMEOUT', 'UPSTREAM_UNAVAILABLE', 'SSRF_BLOCKED',
        'CLIENT_ABORTED', 'GATEWAY_ERROR'))
);

-- "Recent requests of a client / service" queries.
CREATE INDEX ix_request_logs_client_created ON request_logs (client_id, created_at DESC);
CREATE INDEX ix_request_logs_service_created ON request_logs (service_id, created_at DESC);
-- Error-rate and rejection analytics by outcome over time.
CREATE INDEX ix_request_logs_outcome_created ON request_logs (outcome, created_at);
-- BRIN: very small index, ideal for time-ordered append-only data (time-range scans and retention).
CREATE INDEX ix_request_logs_created_brin ON request_logs USING brin (created_at);

COMMENT ON TABLE request_logs IS 'One row per request that reached the gateway application (best-effort persistence).';
COMMENT ON COLUMN request_logs.path IS 'Raw request path only; query strings, headers and bodies are never stored.';
COMMENT ON COLUMN request_logs.status_code IS 'Final HTTP status; 499 means the client aborted the request.';
