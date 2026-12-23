package com.richasingh.apigateway.admin.ratelimit;

import static com.richasingh.apigateway.common.model.RateLimitBounds.MAX_BURST_CAPACITY;
import static com.richasingh.apigateway.common.model.RateLimitBounds.MAX_REPLENISH_PERIOD_SECONDS;
import static com.richasingh.apigateway.common.model.RateLimitBounds.MAX_REPLENISH_TOKENS;
import static com.richasingh.apigateway.common.model.RateLimitBounds.MIN_BURST_CAPACITY;
import static com.richasingh.apigateway.common.model.RateLimitBounds.MIN_REPLENISH_PERIOD_SECONDS;
import static com.richasingh.apigateway.common.model.RateLimitBounds.MIN_REPLENISH_TOKENS;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.UUID;

/**
 * Request bodies of the rate-limit management API. The bounds come from {@code RateLimitBounds}, the same contract
 * as the database CHECK constraints and the gateway's Lua script.
 */
public final class RateLimitRequests {

    private RateLimitRequests() {
    }

    /**
     * Token Bucket policy: capacity {@code burstCapacity}, refilled with {@code replenishTokens} every
     * {@code replenishPeriodSeconds}.
     *
     * @param clientId  the client it applies to, or {@code null} for every client
     * @param serviceId the service it applies to, or {@code null} for every service; at least one of the two is
     *                  required (the global default is configuration). The scope cannot be changed later.
     * @param enabled   defaults to {@code true}
     */
    public record Create(
            UUID clientId,
            UUID serviceId,
            @NotNull @Min(MIN_BURST_CAPACITY) @Max(MAX_BURST_CAPACITY) Integer burstCapacity,
            @NotNull @Min(MIN_REPLENISH_TOKENS) @Max(MAX_REPLENISH_TOKENS) Integer replenishTokens,
            @NotNull @Min(MIN_REPLENISH_PERIOD_SECONDS) @Max(MAX_REPLENISH_PERIOD_SECONDS)
            Integer replenishPeriodSeconds,
            Boolean enabled) {
    }

    /**
     * Full replacement of the limits and the enabled flag.
     *
     * @param version the {@code version} returned by the last read; a different current version gives 409
     */
    public record Update(
            @NotNull @Min(MIN_BURST_CAPACITY) @Max(MAX_BURST_CAPACITY) Integer burstCapacity,
            @NotNull @Min(MIN_REPLENISH_TOKENS) @Max(MAX_REPLENISH_TOKENS) Integer replenishTokens,
            @NotNull @Min(MIN_REPLENISH_PERIOD_SECONDS) @Max(MAX_REPLENISH_PERIOD_SECONDS)
            Integer replenishPeriodSeconds,
            @NotNull Boolean enabled,
            @NotNull @PositiveOrZero Long version) {
    }
}
