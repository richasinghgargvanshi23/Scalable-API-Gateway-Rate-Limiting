package com.richasingh.apigateway.gateway.web;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * A deliberate refusal by the gateway (missing or invalid credentials, suspended client, missing access grant,
 * throttling, credential store unavailable). {@link ErrorBoundaryWebFilter} renders it as the carried
 * {@link GatewayError}, with a {@code Retry-After} header when {@link #retryAfter()} is present.
 *
 * <p>No stack trace is captured: these are expected outcomes, not bugs. The message is the fixed error code only.
 */
public final class GatewayRejectionException extends RuntimeException {

    private final transient GatewayError error;
    private final transient Duration retryAfter;
    private final transient Map<String, String> headers;

    public GatewayRejectionException(GatewayError error) {
        this(error, null, null);
    }

    public GatewayRejectionException(GatewayError error, Duration retryAfter, Throwable cause) {
        this(error, retryAfter, cause, Map.of());
    }

    /**
     * @param headers additional response headers (for example {@code X-RateLimit-*}); fixed gateway values only,
     *                never data from the request
     */
    public GatewayRejectionException(GatewayError error, Duration retryAfter, Throwable cause,
                                     Map<String, String> headers) {
        super(Objects.requireNonNull(error, "error").code(), cause, false, false);
        this.error = error;
        this.retryAfter = retryAfter;
        this.headers = Map.copyOf(headers);
    }

    public Map<String, String> headers() {
        return headers;
    }

    public GatewayError error() {
        return error;
    }

    public Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }
}
