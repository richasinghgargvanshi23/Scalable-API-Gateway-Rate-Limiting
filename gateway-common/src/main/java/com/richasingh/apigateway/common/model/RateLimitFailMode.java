package com.richasingh.apigateway.common.model;

/**
 * What the gateway does for a backend service when the rate limiter (Redis) is unavailable.
 * Stored as text in {@code backend_services.rate_limit_fail_mode}.
 */
public enum RateLimitFailMode {

    /** Allow the request without rate limiting (favours availability). Default for general services. */
    OPEN,

    /** Reject the request with 503 (favours protection). Used for sensitive services. */
    CLOSED
}
