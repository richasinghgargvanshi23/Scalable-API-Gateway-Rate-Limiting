package com.richasingh.apigateway.admin.security;

import java.time.Duration;
import java.util.Base64;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/**
 * Admin authentication settings, bound from {@code admin.security.*}.
 *
 * <p>Every rule is checked when the properties are bound, so a misconfigured service fails at startup with a
 * clear message instead of on the first login. Bootstrap administrator credentials are deliberately NOT here:
 * they are read only from operating-system environment variables (see {@code BootstrapAdminInitializer}).
 *
 * @param jwt          access-token settings
 * @param lockout      login-failure counting and lockout settings
 * @param passwordHash BCrypt settings
 * @param login        login endpoint protection: per-IP throttle, password-check capacity, body size
 */
@ConfigurationProperties("admin.security")
public record AdminSecurityProperties(
        @DefaultValue Jwt jwt,
        @DefaultValue Lockout lockout,
        @DefaultValue PasswordHash passwordHash,
        @DefaultValue Login login) {

    /**
     * @param secret    HMAC-SHA256 signing secret (from {@code ADMIN_JWT_SECRET}): standard Base64 that decodes
     *                  to at least 32 bytes. Generate it from a cryptographically secure random source, for
     *                  example {@code openssl rand -base64 48}. Only the encoding and the decoded length can be
     *                  checked here; randomness depends on how the value was generated.
     * @param issuer    value of the {@code iss} claim, checked on every request
     * @param audience  value of the {@code aud} claim, checked on every request
     * @param ttl       token lifetime
     * @param clockSkew tolerance applied to {@code exp}/{@code nbf} checks
     */
    public record Jwt(
            String secret,
            @DefaultValue("apigateway-admin-service") String issuer,
            @DefaultValue("apigateway-admin") String audience,
            @DefaultValue("15m") Duration ttl,
            @DefaultValue("30s") Duration clockSkew) {

        /** HS256 needs a key of at least 256 bits; Nimbus rejects shorter keys. */
        public static final int MIN_SECRET_BYTES = 32;

        public Jwt {
            if (secret == null || secret.isBlank()) {
                throw new IllegalArgumentException(
                        "admin.security.jwt.secret is required: set the ADMIN_JWT_SECRET environment variable");
            }
            if (decode(secret).length < MIN_SECRET_BYTES) {
                throw new IllegalArgumentException("admin.security.jwt.secret (ADMIN_JWT_SECRET) must decode to at least "
                        + MIN_SECRET_BYTES + " bytes for HS256");
            }
            requireText(issuer, "admin.security.jwt.issuer");
            requireText(audience, "admin.security.jwt.audience");
            requirePositive(ttl, "admin.security.jwt.ttl");
            Objects.requireNonNull(clockSkew, "admin.security.jwt.clock-skew must not be null");
            if (clockSkew.isNegative()) {
                throw new IllegalArgumentException("admin.security.jwt.clock-skew must not be negative");
            }
        }

        /**
         * @return the decoded signing key bytes (a new copy on every call)
         */
        public byte[] secretBytes() {
            return decode(secret);
        }

        /**
         * Standard Base64 (RFC 4648 section 4). Whitespace such as a trailing newline is ignored. The error message
         * never contains the value.
         */
        private static byte[] decode(String value) {
            try {
                return Base64.getDecoder().decode(value.replaceAll("\\s", ""));
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(
                        "admin.security.jwt.secret (ADMIN_JWT_SECRET) must be standard Base64-encoded");
            }
        }

        /** Never print the secret. */
        @Override
        public String toString() {
            return "Jwt[secret=****, issuer=" + issuer + ", audience=" + audience + ", ttl=" + ttl
                    + ", clockSkew=" + clockSkew + "]";
        }
    }

    /**
     * @param maxAttempts     failed attempts that lock a username
     * @param failureWindow   how long failures are remembered before the count starts again
     * @param lockoutDuration how long a username stays locked, counted from the failure that locked it
     */
    public record Lockout(
            @DefaultValue("5") int maxAttempts,
            @DefaultValue("15m") Duration failureWindow,
            @DefaultValue("15m") Duration lockoutDuration) {

        public Lockout {
            if (maxAttempts < 1) {
                throw new IllegalArgumentException("admin.security.lockout.max-attempts must be at least 1");
            }
            requirePositive(failureWindow, "admin.security.lockout.failure-window");
            requirePositive(lockoutDuration, "admin.security.lockout.lockout-duration");
        }
    }

    /**
     * @param bcryptStrength BCrypt cost factor (log2 of the number of rounds), 4–31
     */
    public record PasswordHash(@DefaultValue("12") int bcryptStrength) {

        public PasswordHash {
            if (bcryptStrength < 4 || bcryptStrength > 31) {
                throw new IllegalArgumentException(
                        "admin.security.password-hash.bcrypt-strength must be between 4 and 31");
            }
        }
    }

    /**
     * @param ipMaxRequests                login requests allowed per client IP per {@code ipWindow}
     * @param ipWindow                     length of the per-IP counting window
     * @param maxConcurrentPasswordChecks  simultaneous BCrypt checks allowed in this instance;
     *                                     0 means the number of available CPU cores
     * @param permitWait                   how long a login waits for a free password-check slot
     * @param capacityRetryAfter           Retry-After sent when no slot became free
     * @param maxRequestSize               largest accepted login request body
     */
    public record Login(
            @DefaultValue("20") int ipMaxRequests,
            @DefaultValue("1m") Duration ipWindow,
            @DefaultValue("0") int maxConcurrentPasswordChecks,
            @DefaultValue("200ms") Duration permitWait,
            @DefaultValue("1s") Duration capacityRetryAfter,
            @DefaultValue("2KB") DataSize maxRequestSize) {

        public Login {
            if (ipMaxRequests < 1) {
                throw new IllegalArgumentException("admin.security.login.ip-max-requests must be at least 1");
            }
            requirePositive(ipWindow, "admin.security.login.ip-window");
            if (maxConcurrentPasswordChecks < 0) {
                throw new IllegalArgumentException(
                        "admin.security.login.max-concurrent-password-checks must not be negative");
            }
            Objects.requireNonNull(permitWait, "admin.security.login.permit-wait must not be null");
            if (permitWait.isNegative()) {
                throw new IllegalArgumentException("admin.security.login.permit-wait must not be negative");
            }
            requirePositive(capacityRetryAfter, "admin.security.login.capacity-retry-after");
            Objects.requireNonNull(maxRequestSize, "admin.security.login.max-request-size must not be null");
            if (maxRequestSize.toBytes() < 256) {
                throw new IllegalArgumentException("admin.security.login.max-request-size must be at least 256B");
            }
        }

        /** The configured password-check limit, or the number of CPU cores when it is 0. */
        public int effectiveMaxConcurrentPasswordChecks() {
            return maxConcurrentPasswordChecks > 0
                    ? maxConcurrentPasswordChecks
                    : Runtime.getRuntime().availableProcessors();
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be a positive duration");
        }
    }
}
