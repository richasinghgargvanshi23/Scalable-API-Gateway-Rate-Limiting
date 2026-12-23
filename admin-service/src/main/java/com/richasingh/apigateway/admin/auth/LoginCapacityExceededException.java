package com.richasingh.apigateway.admin.auth;

import java.time.Duration;

/**
 * Login is refused because every password-check slot of this instance is busy.
 */
public class LoginCapacityExceededException extends LoginRejectedException {

    public LoginCapacityExceededException(Duration retryAfter) {
        super("Login capacity exhausted", retryAfter);
    }
}
