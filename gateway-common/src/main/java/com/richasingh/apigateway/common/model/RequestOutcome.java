package com.richasingh.apigateway.common.model;

/**
 * Classification of how a request through the gateway ended. Stored as text in {@code request_logs.outcome}.
 *
 * <p>The gateway writes these values and the admin service reads them, so the enum lives in this shared
 * module. The database CHECK constraint {@code ck_request_logs_outcome} lists the same values; an
 * integration test inserts every constant to prove the two never drift apart.
 */
public enum RequestOutcome {

    SUCCESS,
    UPSTREAM_CLIENT_ERROR,
    UPSTREAM_ERROR,
    AUTH_MISSING,
    AUTH_INVALID,
    CLIENT_SUSPENDED,
    AUTH_THROTTLED,
    FORBIDDEN_SERVICE,
    ROUTE_NOT_FOUND,
    RATE_LIMITED,
    RATE_LIMIT_UNAVAILABLE,
    UPSTREAM_TIMEOUT,
    UPSTREAM_UNAVAILABLE,
    SSRF_BLOCKED,
    CLIENT_ABORTED,
    GATEWAY_ERROR
}
