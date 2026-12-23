package com.richasingh.apigateway.admin.auth;

import java.time.Duration;

/**
 * Login is refused because the username is locked after too many attempts.
 *
 * <p>Unknown usernames are locked in the same way, so this reveals nothing about which accounts exist.
 */
public class AccountLockedException extends LoginRejectedException {

    public AccountLockedException(Duration retryAfter) {
        super("Too many failed login attempts", retryAfter);
    }
}
