package com.richasingh.apigateway.admin.auth;

/**
 * Login is refused because the failure counter (Redis) cannot be reached.
 *
 * <p>Login fails closed: brute-force protection must not silently switch off when Redis is down.
 */
public class LoginUnavailableException extends RuntimeException {

    public LoginUnavailableException(Throwable cause) {
        super("Login is temporarily unavailable", cause);
    }
}
