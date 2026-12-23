package com.richasingh.apigateway.gateway.web;

/**
 * How a request ended, as recorded in the request log line and in {@code request_logs.outcome} (architecture
 * section 4.3). The names are exactly those of the shared {@code RequestOutcome} (a unit test checks this).
 */
public enum GatewayOutcome {

    /** The backend answered with 1xx, 2xx or 3xx (or a gateway-local endpoint such as health succeeded). */
    SUCCESS,
    /** The backend answered with 4xx; passed through unchanged. */
    UPSTREAM_CLIENT_ERROR,
    /** The backend answered with 5xx; passed through unchanged. */
    UPSTREAM_ERROR,
    /** No {@code X-API-Key} header, or a value that cannot be an API key (wrong format, repeated header). */
    AUTH_MISSING,
    /** A well-formed key that is unknown, revoked or expired. */
    AUTH_INVALID,
    /** A valid key whose client is suspended. */
    CLIENT_SUSPENDED,
    /** Too many failed authentication attempts from the caller's address. */
    AUTH_THROTTLED,
    /** An authenticated client without an access grant for the matched backend service. */
    FORBIDDEN_SERVICE,
    /** No route matches the path (or the path is not exposed). */
    ROUTE_NOT_FOUND,
    /** The client's token bucket for this service is empty. */
    RATE_LIMITED,
    /** The bucket could not be checked (Redis unavailable) and the service is configured to fail closed. */
    RATE_LIMIT_UNAVAILABLE,
    /** The backend did not answer within the route's response timeout. */
    UPSTREAM_TIMEOUT,
    /** The backend could not be reached (connection refused or timed out, DNS failure, pool exhausted, open circuit). */
    UPSTREAM_UNAVAILABLE,
    /**
     * The route's concurrent-call limit (Resilience4j bulkhead, per gateway instance) was reached; the backend was
     * not called. Not a backend failure: it is not counted by the route's circuit breaker. Allowed in
     * {@code request_logs} since migration V9.
     */
    CONCURRENCY_LIMITED,
    /** The destination resolved at connection time is not allowed by the SSRF policy. */
    SSRF_BLOCKED,
    /** The client went away before the response was complete. */
    CLIENT_ABORTED,
    /**
     * The gateway refused a malformed request before routing (for example a path the Spring Security firewall
     * rejects). Allowed in {@code request_logs} since migration V8.
     */
    REQUEST_REJECTED,
    /** An unexpected gateway failure. */
    GATEWAY_ERROR
}
