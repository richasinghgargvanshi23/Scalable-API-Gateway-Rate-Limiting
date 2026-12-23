package com.richasingh.apigateway.admin.backendservice;

import com.richasingh.apigateway.common.model.RateLimitFailMode;
import java.time.Instant;
import java.util.UUID;

/**
 * A backend service and its route settings, as returned by the management API.
 *
 * @param version optimistic-locking version; send it back with an update
 */
public record BackendServiceResponse(
        UUID id,
        String name,
        String routeId,
        String pathPrefix,
        String targetUri,
        int stripPrefix,
        int connectTimeoutMs,
        int responseTimeoutMs,
        boolean retryEnabled,
        RateLimitFailMode rateLimitFailMode,
        boolean enabled,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    static BackendServiceResponse from(BackendService service) {
        return new BackendServiceResponse(service.getId(), service.getName(), service.getRouteId(),
                service.getPathPrefix(), service.getTargetUri(), service.getStripPrefix(),
                service.getConnectTimeoutMs(), service.getResponseTimeoutMs(), service.isRetryEnabled(),
                service.getRateLimitFailMode(), service.isEnabled(), service.getVersion(), service.getCreatedAt(),
                service.getUpdatedAt());
    }
}
