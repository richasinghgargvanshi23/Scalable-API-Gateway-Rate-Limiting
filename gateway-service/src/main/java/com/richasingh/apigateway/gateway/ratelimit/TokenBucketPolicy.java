package com.richasingh.apigateway.gateway.ratelimit;

import com.richasingh.apigateway.common.model.RateLimitBounds;
import java.util.Objects;
import java.util.UUID;

/**
 * A validated token-bucket limit: at most {@code burstCapacity} requests at once, refilled by
 * {@code replenishTokens} every {@code replenishPeriodSeconds}.
 *
 * @param policyId {@code null} only for the configured default policy
 * @param scope    which kind of policy matched (precedence order of {@link Scope})
 */
public record TokenBucketPolicy(
        UUID policyId,
        Scope scope,
        int burstCapacity,
        int replenishTokens,
        int replenishPeriodSeconds) {

    /** Kinds of policy, most specific first; the first that matches a request decides its limit. */
    public enum Scope {
        /** Stored for this client and this service. */
        CLIENT_SERVICE,
        /** Stored for this client, any service: one bucket per client shared by all its services. */
        CLIENT,
        /** Stored for this service, any client: each client gets its own bucket of this size on the service. */
        SERVICE,
        /** Configured default, per client and service. */
        DEFAULT
    }

    public TokenBucketPolicy {
        Objects.requireNonNull(scope, "scope");
        if ((policyId == null) != (scope == Scope.DEFAULT)) {
            throw new IllegalArgumentException("Only the default policy has no id");
        }
        String problem = boundsProblem(burstCapacity, replenishTokens, replenishPeriodSeconds);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
    }

    public long replenishPeriodMillis() {
        return replenishPeriodSeconds * 1000L;
    }

    /**
     * Checks the values against {@link RateLimitBounds}, the contract shared with the database constraints and the
     * Lua script (whose fixed-point arithmetic is exact only within them).
     *
     * @return a description of the first violation, or {@code null} if the values are valid
     */
    static String boundsProblem(int burstCapacity, int replenishTokens, int replenishPeriodSeconds) {
        if (burstCapacity < RateLimitBounds.MIN_BURST_CAPACITY || burstCapacity > RateLimitBounds.MAX_BURST_CAPACITY) {
            return "burst capacity must be between " + RateLimitBounds.MIN_BURST_CAPACITY + " and "
                    + RateLimitBounds.MAX_BURST_CAPACITY;
        }
        if (replenishTokens < RateLimitBounds.MIN_REPLENISH_TOKENS
                || replenishTokens > RateLimitBounds.MAX_REPLENISH_TOKENS) {
            return "replenish tokens must be between " + RateLimitBounds.MIN_REPLENISH_TOKENS + " and "
                    + RateLimitBounds.MAX_REPLENISH_TOKENS;
        }
        if (replenishPeriodSeconds < RateLimitBounds.MIN_REPLENISH_PERIOD_SECONDS
                || replenishPeriodSeconds > RateLimitBounds.MAX_REPLENISH_PERIOD_SECONDS) {
            return "replenish period must be between " + RateLimitBounds.MIN_REPLENISH_PERIOD_SECONDS + " and "
                    + RateLimitBounds.MAX_REPLENISH_PERIOD_SECONDS + " seconds";
        }
        return null;
    }
}
