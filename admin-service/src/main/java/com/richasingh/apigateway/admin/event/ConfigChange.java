package com.richasingh.apigateway.admin.event;

import com.richasingh.apigateway.common.event.ConfigChangeType;
import java.util.Objects;
import java.util.UUID;

/**
 * Application event raised by a management service inside its transaction. {@link ConfigChangePublisher} forwards
 * it to Redis only after the transaction has committed, so gateways are never told about a change that was rolled
 * back.
 */
public record ConfigChange(ConfigChangeType type, UUID clientId, UUID serviceId, UUID apiKeyId, String apiKeyHash) {

    public ConfigChange {
        Objects.requireNonNull(type, "type must not be null");
    }

    public static ConfigChange routesChanged(UUID serviceId) {
        return new ConfigChange(ConfigChangeType.ROUTES_CHANGED, null, serviceId, null, null);
    }

    public static ConfigChange apiKeyRevoked(UUID clientId, UUID apiKeyId, String apiKeyHash) {
        return new ConfigChange(ConfigChangeType.API_KEY_REVOKED, clientId, null, apiKeyId, apiKeyHash);
    }

    public static ConfigChange clientChanged(UUID clientId) {
        return new ConfigChange(ConfigChangeType.CLIENT_CHANGED, clientId, null, null, null);
    }

    public static ConfigChange rateLimitsChanged(UUID clientId, UUID serviceId) {
        return new ConfigChange(ConfigChangeType.RATE_LIMITS_CHANGED, clientId, serviceId, null, null);
    }

    public static ConfigChange accessChanged(UUID clientId, UUID serviceId) {
        return new ConfigChange(ConfigChangeType.ACCESS_CHANGED, clientId, serviceId, null, null);
    }
}
