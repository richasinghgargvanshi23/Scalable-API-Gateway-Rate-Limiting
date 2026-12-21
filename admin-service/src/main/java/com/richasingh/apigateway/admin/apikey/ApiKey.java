package com.richasingh.apigateway.admin.apikey;

import com.richasingh.apigateway.admin.client.Client;
import com.richasingh.apigateway.admin.shared.persistence.UuidEntity;
import com.richasingh.apigateway.common.model.ApiKeyStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Objects;
import org.hibernate.annotations.CreationTimestamp;

/**
 * An API key issued to a client. Only the HMAC hash of the key is persisted.
 *
 * <p>Design notes:
 * <ul>
 *   <li>Revocation is one-way and always records the revocation time, matching the database constraint
 *       {@code ck_api_keys_revocation_consistent}.</li>
 *   <li>{@code last_used_at} is written by the gateway, so it is mapped read-only here. Otherwise every
 *       admin update of a key (for example a revocation) would overwrite the gateway's newer value with the
 *       stale value loaded into this entity.</li>
 * </ul>
 */
@Entity
@Table(name = "api_keys")
public class ApiKey extends UuidEntity {

    /** Same rules as the database constraints {@code ck_api_keys_key_prefix_format} / {@code ..._key_hash_format}. */
    public static final String KEY_PREFIX_PATTERN = "^[A-Za-z0-9_-]{4,12}$";
    public static final String KEY_HASH_PATTERN = "^[0-9a-f]{64}$";

    @NotNull
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "client_id", nullable = false, updatable = false)
    private Client client;

    @NotBlank
    @Size(max = 100)
    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @NotNull
    @Pattern(regexp = KEY_PREFIX_PATTERN)
    @Column(name = "key_prefix", nullable = false, updatable = false, length = 12)
    private String keyPrefix;

    @NotNull
    @Pattern(regexp = KEY_HASH_PATTERN)
    @Column(name = "key_hash", nullable = false, updatable = false, length = 64)
    private String keyHash;

    @NotNull
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private ApiKeyStatus status = ApiKeyStatus.ACTIVE;

    @Column(name = "expires_at", updatable = false)
    private Instant expiresAt;

    @Column(name = "last_used_at", insertable = false, updatable = false)
    private Instant lastUsedAt;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** Required by JPA. */
    protected ApiKey() {
    }

    /**
     * @param keyPrefix non-secret leading characters of the key, for display
     * @param keyHash   lower-case hex HMAC-SHA256 of the full key
     * @param expiresAt expiry time, or {@code null} for a key that does not expire
     */
    public ApiKey(Client client, String name, String keyPrefix, String keyHash, Instant expiresAt) {
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.name = Objects.requireNonNull(name, "name must not be null").trim();
        this.keyPrefix = Objects.requireNonNull(keyPrefix, "keyPrefix must not be null");
        this.keyHash = Objects.requireNonNull(keyHash, "keyHash must not be null");
        this.expiresAt = expiresAt;
    }

    /**
     * Permanently revokes the key.
     *
     * @throws IllegalStateException if the key is already revoked
     */
    public void revoke(Instant revokedAt) {
        Objects.requireNonNull(revokedAt, "revokedAt must not be null");
        if (status == ApiKeyStatus.REVOKED) {
            throw new IllegalStateException("API key " + getId() + " is already revoked");
        }
        this.status = ApiKeyStatus.REVOKED;
        this.revokedAt = revokedAt;
    }

    public Client getClient() {
        return client;
    }

    public String getName() {
        return name;
    }

    public String getKeyPrefix() {
        return keyPrefix;
    }

    public String getKeyHash() {
        return keyHash;
    }

    public ApiKeyStatus getStatus() {
        return status;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getLastUsedAt() {
        return lastUsedAt;
    }

    public Instant getRevokedAt() {
        return revokedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
