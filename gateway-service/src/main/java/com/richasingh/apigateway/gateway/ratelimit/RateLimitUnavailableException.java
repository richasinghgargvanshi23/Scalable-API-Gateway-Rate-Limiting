package com.richasingh.apigateway.gateway.ratelimit;

/** The bucket could not be updated (Redis slow, down, or its circuit open). Carries no request data. */
public final class RateLimitUnavailableException extends RuntimeException {

    public RateLimitUnavailableException(Throwable cause) {
        super("Rate limit state unavailable", cause, false, false);
    }
}
