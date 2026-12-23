package com.richasingh.apigateway.admin.apikey;

import com.richasingh.apigateway.common.model.ApiKeyStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * An API key without any secret material: neither the key nor its hash is ever part of this response.
 *
 * @param keyPrefix  the first 12 characters of the key, for recognising it
 * @param lastUsedAt written by the gateway (later phases); {@code null} until then
 */
public record ApiKeyResponse(
        UUID id,
        UUID clientId,
        String name,
        String keyPrefix,
        ApiKeyStatus status,
        Instant expiresAt,
        Instant lastUsedAt,
        Instant revokedAt,
        Instant createdAt) {

    static ApiKeyResponse from(ApiKey key) {
        return new ApiKeyResponse(key.getId(), key.getClient().getId(), key.getName(), key.getKeyPrefix(),
                key.getStatus(), key.getExpiresAt(), key.getLastUsedAt(), key.getRevokedAt(), key.getCreatedAt());
    }
}
