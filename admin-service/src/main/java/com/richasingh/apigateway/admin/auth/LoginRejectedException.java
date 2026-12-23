package com.richasingh.apigateway.admin.auth;

import java.time.Duration;
import java.util.Objects;

/**
 * A login refused for a limited time; the response carries a {@code Retry-After} header.
 */
public abstract class LoginRejectedException extends RuntimeException {

    private final Duration retryAfter;

    protected LoginRejectedException(String message, Duration retryAfter) {
        super(message);
        this.retryAfter = Objects.requireNonNull(retryAfter, "retryAfter must not be null");
    }

    /** Time after which the client may try again. */
    public Duration getRetryAfter() {
        return retryAfter;
    }

    /** {@link #getRetryAfter()} in whole seconds, rounded up and at least 1, for the Retry-After header. */
    public long getRetryAfterSeconds() {
        long millis = Math.max(retryAfter.toMillis(), 1);
        return (millis + 999) / 1000;
    }
}
