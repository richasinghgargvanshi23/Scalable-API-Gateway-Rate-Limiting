package com.richasingh.apigateway.gateway.clientcontext;

import java.util.Objects;
import java.util.UUID;

/**
 * The authenticated caller of a gateway request: the client and the key it used. Never holds the key itself.
 */
public record ClientPrincipal(UUID clientId, UUID apiKeyId) {

    public ClientPrincipal {
        Objects.requireNonNull(clientId, "clientId must not be null");
        Objects.requireNonNull(apiKeyId, "apiKeyId must not be null");
    }
}
