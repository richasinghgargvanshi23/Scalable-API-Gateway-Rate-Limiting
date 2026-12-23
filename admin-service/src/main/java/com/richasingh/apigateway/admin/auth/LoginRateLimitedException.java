package com.richasingh.apigateway.admin.auth;

import java.time.Duration;

/**
 * Login is refused because the client IP sent too many login requests in the current window.
 */
public class LoginRateLimitedException extends LoginRejectedException {

    public LoginRateLimitedException(Duration retryAfter) {
        super("Too many login requests from this client", retryAfter);
    }
}
