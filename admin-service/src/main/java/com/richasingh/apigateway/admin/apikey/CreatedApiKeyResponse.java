package com.richasingh.apigateway.admin.apikey;

import com.richasingh.apigateway.common.model.ApiKeyStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * Response to key creation: the only time the full key is ever returned. It cannot be retrieved again; a lost key
 * must be revoked and replaced.
 *
 * @param apiKey the full secret key
 */
public record CreatedApiKeyResponse(
        UUID id,
        UUID clientId,
        String name,
        String keyPrefix,
        ApiKeyStatus status,
        Instant expiresAt,
        Instant createdAt,
        String apiKey) {

    static CreatedApiKeyResponse from(ApiKey key, String plaintextKey) {
        return new CreatedApiKeyResponse(key.getId(), key.getClient().getId(), key.getName(), key.getKeyPrefix(),
                key.getStatus(), key.getExpiresAt(), key.getCreatedAt(), plaintextKey);
    }

    /** Never print the key. */
    @Override
    public String toString() {
        return "CreatedApiKeyResponse[id=" + id + ", clientId=" + clientId + ", keyPrefix=" + keyPrefix
                + ", apiKey=****]";
    }
}
