package com.richasingh.apigateway.gateway.clientcontext;

import com.richasingh.apigateway.common.model.ApiKeyStatus;
import com.richasingh.apigateway.common.model.ClientStatus;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * What the gateway needs to know about a presented API key: the key's and its client's state.
 * Loaded by key hash; the authentication decision itself is made by the security module (Phase 7).
 *
 * @param expiresAt {@code null} when the key never expires
 */
public record ApiKeyCredential(
        UUID apiKeyId,
        UUID clientId,
        ApiKeyStatus keyStatus,
        Instant expiresAt,
        ClientStatus clientStatus) {

    public ApiKeyCredential {
        Objects.requireNonNull(apiKeyId, "apiKeyId must not be null");
        Objects.requireNonNull(clientId, "clientId must not be null");
        Objects.requireNonNull(keyStatus, "keyStatus must not be null");
        Objects.requireNonNull(clientStatus, "clientStatus must not be null");
    }
}
