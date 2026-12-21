package com.richasingh.apigateway.gateway.logging;

import com.richasingh.apigateway.common.model.RequestOutcome;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * One row of {@code request_logs}. It contains only allowlisted, non-sensitive fields: no headers, no query
 * strings, no bodies and no API key material (only the key's id after successful authentication).
 *
 * <p>Nullable fields: {@code clientId}, {@code apiKeyId} (unauthenticated requests), {@code serviceId},
 * {@code routeId} (no route matched) and {@code clientIp}.
 */
public record RequestLogEntry(
        UUID requestId,
        UUID clientId,
        UUID apiKeyId,
        UUID serviceId,
        String routeId,
        String method,
        String path,
        int statusCode,
        RequestOutcome outcome,
        int latencyMs,
        boolean rateLimitDegraded,
        String clientIp,
        String gatewayInstance,
        Instant createdAt) {

    /** Same limit as the {@code request_logs.path} column. */
    public static final int MAX_PATH_LENGTH = 2048;

    public RequestLogEntry {
        Objects.requireNonNull(requestId, "requestId must not be null");
        Objects.requireNonNull(method, "method must not be null");
        Objects.requireNonNull(path, "path must not be null");
        Objects.requireNonNull(outcome, "outcome must not be null");
        Objects.requireNonNull(gatewayInstance, "gatewayInstance must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        if (path.isEmpty() || path.length() > MAX_PATH_LENGTH) {
            throw new IllegalArgumentException("path length must be between 1 and " + MAX_PATH_LENGTH);
        }
        if (statusCode < 100 || statusCode > 599) {
            throw new IllegalArgumentException("statusCode must be between 100 and 599");
        }
        if (latencyMs < 0) {
            throw new IllegalArgumentException("latencyMs must not be negative");
        }
    }
}
