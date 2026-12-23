package com.richasingh.apigateway.admin.ratelimit;

import java.time.Instant;
import java.util.UUID;

/**
 * A rate-limit policy as returned by the management API.
 *
 * @param clientId  {@code null} means every client
 * @param serviceId {@code null} means every service
 * @param version   optimistic-locking version; send it back with an update
 */
public record RateLimitResponse(
        UUID id,
        UUID clientId,
        UUID serviceId,
        int burstCapacity,
        int replenishTokens,
        int replenishPeriodSeconds,
        boolean enabled,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    static RateLimitResponse from(RateLimitConfig config) {
        return new RateLimitResponse(config.getId(),
                config.getClient() == null ? null : config.getClient().getId(),
                config.getService() == null ? null : config.getService().getId(),
                config.getBurstCapacity(), config.getReplenishTokens(), config.getReplenishPeriodSeconds(),
                config.isEnabled(), config.getVersion(), config.getCreatedAt(), config.getUpdatedAt());
    }
}
