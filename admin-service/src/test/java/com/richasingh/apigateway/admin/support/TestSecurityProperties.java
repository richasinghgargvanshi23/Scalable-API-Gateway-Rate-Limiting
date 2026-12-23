package com.richasingh.apigateway.admin.support;

import com.richasingh.apigateway.admin.security.AdminSecurityProperties;
import java.time.Duration;
import org.springframework.util.unit.DataSize;

/**
 * Builds {@link AdminSecurityProperties} for tests that do not start Spring, with the production defaults
 * unless a value is overridden.
 */
public final class TestSecurityProperties {

    private String secret = TestSecrets.jwtSecret();
    private int maxAttempts = 5;
    private Duration failureWindow = Duration.ofMinutes(15);
    private Duration lockoutDuration = Duration.ofMinutes(15);
    private int ipMaxRequests = 20;
    private Duration ipWindow = Duration.ofMinutes(1);
    private int maxConcurrentPasswordChecks = 4;
    private Duration permitWait = Duration.ZERO;
    private Duration capacityRetryAfter = Duration.ofSeconds(1);

    private TestSecurityProperties() {
    }

    public static TestSecurityProperties defaults() {
        return new TestSecurityProperties();
    }

    public TestSecurityProperties secret(String value) {
        this.secret = value;
        return this;
    }

    public TestSecurityProperties lockout(Duration window, Duration duration) {
        this.failureWindow = window;
        this.lockoutDuration = duration;
        return this;
    }

    public TestSecurityProperties ipLimit(int maxRequests, Duration window) {
        this.ipMaxRequests = maxRequests;
        this.ipWindow = window;
        return this;
    }

    public TestSecurityProperties passwordChecks(int maxConcurrent, Duration wait) {
        this.maxConcurrentPasswordChecks = maxConcurrent;
        this.permitWait = wait;
        return this;
    }

    public TestSecurityProperties capacityRetryAfter(Duration value) {
        this.capacityRetryAfter = value;
        return this;
    }

    public AdminSecurityProperties build() {
        return new AdminSecurityProperties(
                new AdminSecurityProperties.Jwt(secret, "apigateway-admin-service", "apigateway-admin",
                        Duration.ofMinutes(15), Duration.ofSeconds(30)),
                new AdminSecurityProperties.Lockout(maxAttempts, failureWindow, lockoutDuration),
                new AdminSecurityProperties.PasswordHash(4),
                new AdminSecurityProperties.Login(ipMaxRequests, ipWindow, maxConcurrentPasswordChecks, permitWait,
                        capacityRetryAfter, DataSize.ofKilobytes(2)));
    }
}
