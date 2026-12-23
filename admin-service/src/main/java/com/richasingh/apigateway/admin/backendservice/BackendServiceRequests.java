package com.richasingh.apigateway.admin.backendservice;

import com.richasingh.apigateway.common.model.RateLimitFailMode;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * Request bodies of the backend service management API. The rules mirror the database CHECK constraints; the target
 * URL additionally has to pass the SSRF policy in the service layer.
 */
public final class BackendServiceRequests {

    private BackendServiceRequests() {
    }

    /**
     * Optional fields default to: no prefix stripping, 2 s connect / 5 s response timeout, retries on, fail-open rate
     * limiting, enabled.
     *
     * @param routeId    lower-case slug used as the gateway route id; cannot be changed later
     * @param pathPrefix requests under this path are routed to the service, for example {@code /api/orders}
     * @param targetUri  base URL of the service, for example {@code https://orders.internal:8443} (no path)
     */
    public record Create(
            @NotBlank @Size(max = 100) String name,
            @NotNull @Pattern(regexp = BackendService.ROUTE_ID_PATTERN) String routeId,
            @NotNull @Size(max = 200) @Pattern(regexp = BackendService.PATH_PREFIX_PATTERN) String pathPrefix,
            @NotBlank @Size(max = 500) String targetUri,
            @Min(0) @Max(10) Integer stripPrefix,
            @Min(100) @Max(30_000) Integer connectTimeoutMs,
            @Min(100) @Max(120_000) Integer responseTimeoutMs,
            Boolean retryEnabled,
            RateLimitFailMode rateLimitFailMode,
            Boolean enabled) {
    }

    /**
     * Full replacement of every changeable field (the route id is fixed).
     *
     * @param version the {@code version} returned by the last read; a different current version gives 409
     */
    public record Update(
            @NotBlank @Size(max = 100) String name,
            @NotNull @Size(max = 200) @Pattern(regexp = BackendService.PATH_PREFIX_PATTERN) String pathPrefix,
            @NotBlank @Size(max = 500) String targetUri,
            @NotNull @Min(0) @Max(10) Integer stripPrefix,
            @NotNull @Min(100) @Max(30_000) Integer connectTimeoutMs,
            @NotNull @Min(100) @Max(120_000) Integer responseTimeoutMs,
            @NotNull Boolean retryEnabled,
            @NotNull RateLimitFailMode rateLimitFailMode,
            @NotNull Boolean enabled,
            @NotNull @PositiveOrZero Long version) {
    }
}
