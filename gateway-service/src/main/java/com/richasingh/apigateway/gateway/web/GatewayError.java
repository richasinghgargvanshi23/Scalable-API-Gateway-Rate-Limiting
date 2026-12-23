package com.richasingh.apigateway.gateway.web;

import java.util.Objects;
import org.springframework.http.HttpStatus;

/**
 * A gateway-generated error response: status, outcome and fixed, generic texts. Nothing in it comes from the failed
 * request, the backend or the exception, so it can never leak a stack trace, a credential or a backend address.
 *
 * @param status  HTTP status returned to the client
 * @param outcome outcome recorded in the request log
 * @param code    stable machine-readable error code in the response body
 * @param detail  human-readable explanation in the response body
 */
public record GatewayError(HttpStatus status, GatewayOutcome outcome, String code, String detail) {

    public GatewayError {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(detail, "detail");
    }

    /**
     * Missing or malformed key. Same status, code and text as {@link #AUTH_INVALID}: the response never tells a
     * caller whether a key exists, was revoked or has expired. Only the logged outcome differs.
     */
    public static final GatewayError AUTH_MISSING = new GatewayError(HttpStatus.UNAUTHORIZED,
            GatewayOutcome.AUTH_MISSING, "UNAUTHORIZED", "A valid API key is required in the X-API-Key header.");

    /** Unknown, revoked or expired key; indistinguishable from {@link #AUTH_MISSING} for the caller. */
    public static final GatewayError AUTH_INVALID = new GatewayError(HttpStatus.UNAUTHORIZED,
            GatewayOutcome.AUTH_INVALID, "UNAUTHORIZED", "A valid API key is required in the X-API-Key header.");

    public static final GatewayError CLIENT_SUSPENDED = new GatewayError(HttpStatus.FORBIDDEN,
            GatewayOutcome.CLIENT_SUSPENDED, "CLIENT_SUSPENDED", "The API client is suspended.");

    public static final GatewayError FORBIDDEN_SERVICE = new GatewayError(HttpStatus.FORBIDDEN,
            GatewayOutcome.FORBIDDEN_SERVICE, "FORBIDDEN", "The API client is not allowed to call this service.");

    public static final GatewayError AUTH_THROTTLED = new GatewayError(HttpStatus.TOO_MANY_REQUESTS,
            GatewayOutcome.AUTH_THROTTLED, "TOO_MANY_FAILED_ATTEMPTS",
            "Too many failed authentication attempts. Try again later.");

    /**
     * Credentials or access grants cannot be checked (database unreachable or too slow). The gateway fails closed
     * instead of serving stale or unchecked data. Logged as {@code GATEWAY_ERROR}, the closest stored outcome.
     */
    public static final GatewayError AUTH_UNAVAILABLE = new GatewayError(HttpStatus.SERVICE_UNAVAILABLE,
            GatewayOutcome.GATEWAY_ERROR, "AUTH_UNAVAILABLE",
            "Credentials cannot be verified right now. Try again later.");

    /** The client's token bucket is empty; sent with {@code Retry-After} and the {@code X-RateLimit-*} headers. */
    public static final GatewayError RATE_LIMITED = new GatewayError(HttpStatus.TOO_MANY_REQUESTS,
            GatewayOutcome.RATE_LIMITED, "RATE_LIMITED",
            "Rate limit exceeded. Retry after the number of seconds in the Retry-After header.");

    /** Redis is unavailable and the service fails closed: no request passes without a rate-limit check. */
    public static final GatewayError RATE_LIMIT_UNAVAILABLE = new GatewayError(HttpStatus.SERVICE_UNAVAILABLE,
            GatewayOutcome.RATE_LIMIT_UNAVAILABLE, "RATE_LIMIT_UNAVAILABLE",
            "The rate limit cannot be checked right now. Try again later.");

    public static final GatewayError ROUTE_NOT_FOUND = new GatewayError(HttpStatus.NOT_FOUND,
            GatewayOutcome.ROUTE_NOT_FOUND, "ROUTE_NOT_FOUND", "No route matches the requested path.");

    public static final GatewayError UPSTREAM_TIMEOUT = new GatewayError(HttpStatus.GATEWAY_TIMEOUT,
            GatewayOutcome.UPSTREAM_TIMEOUT, "UPSTREAM_TIMEOUT", "The upstream service did not respond in time.");

    public static final GatewayError UPSTREAM_UNAVAILABLE = new GatewayError(HttpStatus.SERVICE_UNAVAILABLE,
            GatewayOutcome.UPSTREAM_UNAVAILABLE, "UPSTREAM_UNAVAILABLE",
            "The upstream service is currently unavailable.");

    /**
     * The route's concurrent-call limit (Resilience4j bulkhead, {@code GATEWAY_ROUTE_MAX_CONCURRENT_CALLS} per route
     * and gateway instance) is reached. The backend was not called; the detail names no route or limit.
     */
    public static final GatewayError UPSTREAM_CONCURRENCY_LIMIT = new GatewayError(HttpStatus.SERVICE_UNAVAILABLE,
            GatewayOutcome.CONCURRENCY_LIMITED, "UPSTREAM_CONCURRENCY_LIMIT",
            "Too many concurrent requests to this service. Try again shortly.");

    public static final GatewayError SSRF_BLOCKED = new GatewayError(HttpStatus.BAD_GATEWAY,
            GatewayOutcome.SSRF_BLOCKED, "SSRF_BLOCKED",
            "The upstream destination is not allowed by the gateway's security policy.");

    public static final GatewayError GATEWAY_ERROR = new GatewayError(HttpStatus.INTERNAL_SERVER_ERROR,
            GatewayOutcome.GATEWAY_ERROR, "GATEWAY_ERROR", "The gateway could not process the request.");

    /** A client error detected by the gateway (malformed request, unsupported media type, body too large, ...). */
    public static GatewayError badRequest(HttpStatus status) {
        return new GatewayError(status, GatewayOutcome.REQUEST_REJECTED, "BAD_REQUEST",
                "The request was rejected by the gateway.");
    }
}
