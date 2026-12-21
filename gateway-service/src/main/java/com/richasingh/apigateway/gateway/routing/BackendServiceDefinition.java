package com.richasingh.apigateway.gateway.routing;

import com.richasingh.apigateway.common.model.RateLimitFailMode;
import java.util.Objects;
import java.util.UUID;

/**
 * Route settings of one enabled backend service, as needed to build a gateway route (Phase 6).
 */
public record BackendServiceDefinition(
        UUID serviceId,
        String routeId,
        String pathPrefix,
        String targetUri,
        int stripPrefix,
        int connectTimeoutMs,
        int responseTimeoutMs,
        boolean retryEnabled,
        RateLimitFailMode rateLimitFailMode) {

    public BackendServiceDefinition {
        Objects.requireNonNull(serviceId, "serviceId must not be null");
        Objects.requireNonNull(routeId, "routeId must not be null");
        Objects.requireNonNull(pathPrefix, "pathPrefix must not be null");
        Objects.requireNonNull(targetUri, "targetUri must not be null");
        Objects.requireNonNull(rateLimitFailMode, "rateLimitFailMode must not be null");
    }
}
