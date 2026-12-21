package com.richasingh.apigateway.gateway.clientcontext;

import java.util.Objects;
import java.util.UUID;

/**
 * One authorization grant: the client may call the backend service.
 */
public record AccessGrant(UUID clientId, UUID serviceId) {

    public AccessGrant {
        Objects.requireNonNull(clientId, "clientId must not be null");
        Objects.requireNonNull(serviceId, "serviceId must not be null");
    }
}
