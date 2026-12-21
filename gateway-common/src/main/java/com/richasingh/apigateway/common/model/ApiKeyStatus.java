package com.richasingh.apigateway.common.model;

/**
 * Lifecycle state of an API key. Stored as text in {@code api_keys.status}.
 *
 * <p>Revocation is permanent: a revoked key is never re-activated; the client is issued a new key instead.
 */
public enum ApiKeyStatus {

    ACTIVE,

    REVOKED
}
