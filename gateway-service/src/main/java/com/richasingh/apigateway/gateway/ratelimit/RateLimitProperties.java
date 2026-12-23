package com.richasingh.apigateway.gateway.ratelimit;

import com.richasingh.apigateway.common.model.RateLimitBounds;
import java.time.Duration;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Distributed rate limiting (architecture sections 5 and 6), {@code gateway.rate-limit.*}.
 *
 * @param enabled               whether requests are rate limited at all
 * @param redisTimeout          how long one bucket update may wait for Redis before the service's fail mode applies
 * @param policyRefreshInterval periodic reload of the policies, in addition to {@code RATE_LIMITS_CHANGED} events
 * @param policyLoadTimeout     how long one policy reload may take before it is abandoned (the last policies stay)
 * @param failClosedRetryAfter  {@code Retry-After} of the 503 sent by a fail-closed service while Redis is unavailable
 * @param defaultPolicy         the limit for a client and service that no stored policy matches
 * @param circuitBreaker        stops calling Redis for a while after repeated failures (no retry storms)
 */
@ConfigurationProperties("gateway.rate-limit")
public record RateLimitProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("200ms") Duration redisTimeout,
        @DefaultValue("60s") Duration policyRefreshInterval,
        @DefaultValue("5s") Duration policyLoadTimeout,
        @DefaultValue("5s") Duration failClosedRetryAfter,
        @DefaultValue DefaultPolicy defaultPolicy,
        @DefaultValue CircuitBreaker circuitBreaker) {

    public RateLimitProperties {
        requirePositive(redisTimeout, "redis-timeout");
        requirePositive(policyRefreshInterval, "policy-refresh-interval");
        requirePositive(policyLoadTimeout, "policy-load-timeout");
        requirePositive(failClosedRetryAfter, "fail-closed-retry-after");
        if (policyRefreshInterval.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException("gateway.rate-limit.policy-refresh-interval must be at least 1s");
        }
        Objects.requireNonNull(defaultPolicy, "default-policy");
        Objects.requireNonNull(circuitBreaker, "circuit-breaker");
    }

    /**
     * Applied per client and service when no stored policy matches. Its values must respect the same bounds as
     * stored policies ({@link RateLimitBounds}); otherwise the gateway does not start.
     *
     * @param enabled                {@code false}: requests that match no stored policy are not limited
     * @param burstCapacity          C, the largest burst
     * @param replenishTokens        tokens added per period
     * @param replenishPeriodSeconds the period
     */
    public record DefaultPolicy(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("100") int burstCapacity,
            @DefaultValue("100") int replenishTokens,
            @DefaultValue("60") int replenishPeriodSeconds) {

        public DefaultPolicy {
            String problem = TokenBucketPolicy.boundsProblem(burstCapacity, replenishTokens, replenishPeriodSeconds);
            if (problem != null) {
                throw new IllegalArgumentException("gateway.rate-limit.default-policy: " + problem);
            }
        }
    }

    /**
     * Circuit breaker around the Redis bucket update. While it is open, no Redis call is made and the service's fail
     * mode applies at once, so an outage costs neither a timeout per request nor a flood of reconnect attempts.
     *
     * @param failureRateThreshold         failure percentage (1-100) over the window that opens the breaker
     * @param slidingWindowSize            number of recent calls considered
     * @param minimumNumberOfCalls         calls needed before the rate is evaluated
     * @param waitDurationInOpenState      how long it stays open before trial calls are allowed
     * @param permittedCallsInHalfOpenState trial calls that decide whether it closes again
     */
    public record CircuitBreaker(
            @DefaultValue("50") int failureRateThreshold,
            @DefaultValue("20") int slidingWindowSize,
            @DefaultValue("5") int minimumNumberOfCalls,
            @DefaultValue("5s") Duration waitDurationInOpenState,
            @DefaultValue("3") int permittedCallsInHalfOpenState) {

        public CircuitBreaker {
            if (failureRateThreshold < 1 || failureRateThreshold > 100) {
                throw new IllegalArgumentException(
                        "gateway.rate-limit.circuit-breaker.failure-rate-threshold must be between 1 and 100");
            }
            if (slidingWindowSize < 1 || minimumNumberOfCalls < 1 || permittedCallsInHalfOpenState < 1) {
                throw new IllegalArgumentException("gateway.rate-limit.circuit-breaker sizes must be at least 1");
            }
            requirePositive(waitDurationInOpenState, "circuit-breaker.wait-duration-in-open-state");
        }
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException("gateway.rate-limit." + name + " must be a positive duration");
        }
    }
}
