-- V9: allow the outcome CONCURRENCY_LIMITED in request_logs.
--
-- The gateway refuses a request with 503 UPSTREAM_CONCURRENCY_LIMIT when the route's concurrent-call limit
-- (Resilience4j bulkhead, per gateway instance) is reached; the backend is not called. Such requests are stored
-- with their own outcome, so analytics can tell gateway-side load shedding apart from an unavailable backend.
--
-- Only the check constraint changes: it is re-created with the previous 17 values plus CONCURRENCY_LIMITED. No
-- existing row is changed, and every existing value stays valid.
ALTER TABLE request_logs DROP CONSTRAINT ck_request_logs_outcome;
ALTER TABLE request_logs ADD CONSTRAINT ck_request_logs_outcome CHECK (outcome IN (
    'SUCCESS', 'UPSTREAM_CLIENT_ERROR', 'UPSTREAM_ERROR',
    'AUTH_MISSING', 'AUTH_INVALID', 'CLIENT_SUSPENDED', 'AUTH_THROTTLED',
    'FORBIDDEN_SERVICE', 'ROUTE_NOT_FOUND', 'REQUEST_REJECTED',
    'RATE_LIMITED', 'RATE_LIMIT_UNAVAILABLE',
    'UPSTREAM_TIMEOUT', 'UPSTREAM_UNAVAILABLE', 'CONCURRENCY_LIMITED', 'SSRF_BLOCKED',
    'CLIENT_ABORTED', 'GATEWAY_ERROR'));
