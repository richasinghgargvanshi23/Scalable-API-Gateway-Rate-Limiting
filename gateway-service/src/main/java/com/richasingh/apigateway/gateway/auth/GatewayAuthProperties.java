package com.richasingh.apigateway.gateway.auth;

import com.richasingh.apigateway.common.apikey.ApiKeyHasher;
import java.time.Duration;
import java.util.Base64;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * API-key authentication settings ({@code gateway.auth.*}), checked at startup.
 *
 * @param apiKeyPepper      the HMAC secret keys are hashed with ({@code API_KEY_PEPPER}): standard Base64 of at least
 *                          32 bytes. It must be the value admin-service uses, otherwise no key ever matches. Required;
 *                          there is no default.
 * @param cacheTtl          how long a looked-up key (and a client's access grants) is trusted without asking
 *                          PostgreSQL again. This is the upper bound on how long a revocation can take to apply when
 *                          Redis notifications are not delivered.
 * @param negativeCacheTtl  how long an unknown key hash is remembered, so repeated invalid keys cost no query
 * @param cacheMaximumSize  maximum number of cached key hashes (and, separately, of clients with cached grants)
 * @param lookupTimeout     how long a key or grant lookup may take before the request fails with 503
 * @param throttle          per-address limit on failed authentication attempts
 */
@ConfigurationProperties("gateway.auth")
public record GatewayAuthProperties(
        String apiKeyPepper,
        @DefaultValue("30s") Duration cacheTtl,
        @DefaultValue("30s") Duration negativeCacheTtl,
        @DefaultValue("100000") long cacheMaximumSize,
        @DefaultValue("2s") Duration lookupTimeout,
        @DefaultValue Throttle throttle) {

    public GatewayAuthProperties {
        if (apiKeyPepper == null || apiKeyPepper.isBlank()) {
            throw new IllegalArgumentException(
                    "gateway.auth.api-key-pepper is required: set the API_KEY_PEPPER environment variable");
        }
        if (decode(apiKeyPepper).length < ApiKeyHasher.MIN_PEPPER_BYTES) {
            throw new IllegalArgumentException("gateway.auth.api-key-pepper (API_KEY_PEPPER) must decode to at least "
                    + ApiKeyHasher.MIN_PEPPER_BYTES + " bytes");
        }
        requirePositive(cacheTtl, "cache-ttl");
        requirePositive(negativeCacheTtl, "negative-cache-ttl");
        requirePositive(lookupTimeout, "lookup-timeout");
        if (cacheMaximumSize < 1) {
            throw new IllegalArgumentException("gateway.auth.cache-maximum-size must be at least 1");
        }
        Objects.requireNonNull(throttle, "throttle");
    }

    /** @return the decoded pepper (a new copy on every call) */
    public byte[] pepperBytes() {
        return decode(apiKeyPepper);
    }

    /**
     * Failed-authentication throttle per caller address (architecture section 7.2), kept in Redis so all gateway
     * instances share the count. It fails open: if Redis is slow or down, requests are authenticated normally.
     *
     * @param enabled      whether the throttle is applied
     * @param maxFailures  failed attempts allowed per address within one window; the next attempt gets 429
     * @param window       fixed window that starts with the first failure
     * @param redisTimeout how long a throttle check may wait for Redis before it is skipped
     */
    public record Throttle(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("20") int maxFailures,
            @DefaultValue("1m") Duration window,
            @DefaultValue("250ms") Duration redisTimeout) {

        public Throttle {
            if (maxFailures < 1) {
                throw new IllegalArgumentException("gateway.auth.throttle.max-failures must be at least 1");
            }
            requirePositive(window, "throttle.window");
            requirePositive(redisTimeout, "throttle.redis-timeout");
        }
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException("gateway.auth." + name + " must be a positive duration");
        }
    }

    /** Standard Base64; whitespace is ignored. The error message never contains the value. */
    private static byte[] decode(String value) {
        try {
            return Base64.getDecoder().decode(value.replaceAll("\\s", ""));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(
                    "gateway.auth.api-key-pepper (API_KEY_PEPPER) must be standard Base64-encoded");
        }
    }

    /** Never print the pepper. */
    @Override
    public String toString() {
        return "GatewayAuthProperties[apiKeyPepper=****, cacheTtl=" + cacheTtl + ", negativeCacheTtl="
                + negativeCacheTtl + ", cacheMaximumSize=" + cacheMaximumSize + ", lookupTimeout=" + lookupTimeout
                + ", throttle=" + throttle + "]";
    }
}
