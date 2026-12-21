package com.richasingh.apigateway.gateway.ratelimit;

import java.util.Objects;
import java.util.UUID;

/**
 * One enabled rate-limit policy as stored in the database.
 *
 * @param clientId {@code null} means "any client"
 * @param serviceId {@code null} means "any service"
 */
public record RateLimitPolicyRecord(
        UUID policyId,
        UUID clientId,
        UUID serviceId,
        int burstCapacity,
        int replenishTokens,
        int replenishPeriodSeconds) {

    public RateLimitPolicyRecord {
        Objects.requireNonNull(policyId, "policyId must not be null");
        if (clientId == null && serviceId == null) {
            throw new IllegalArgumentException("A stored policy targets a client, a service, or both");
        }
    }
}
