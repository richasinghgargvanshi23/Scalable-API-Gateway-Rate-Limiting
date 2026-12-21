package com.richasingh.apigateway.admin.ratelimit;

import static com.richasingh.apigateway.common.model.RateLimitBounds.MAX_BURST_CAPACITY;
import static com.richasingh.apigateway.common.model.RateLimitBounds.MAX_REPLENISH_PERIOD_SECONDS;
import static com.richasingh.apigateway.common.model.RateLimitBounds.MAX_REPLENISH_TOKENS;
import static com.richasingh.apigateway.common.model.RateLimitBounds.MIN_BURST_CAPACITY;
import static com.richasingh.apigateway.common.model.RateLimitBounds.MIN_REPLENISH_PERIOD_SECONDS;
import static com.richasingh.apigateway.common.model.RateLimitBounds.MIN_REPLENISH_TOKENS;

import com.richasingh.apigateway.admin.backendservice.BackendService;
import com.richasingh.apigateway.admin.client.Client;
import com.richasingh.apigateway.admin.shared.persistence.UuidEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

/**
 * A Token Bucket policy: burst capacity C, refilled with {@code replenishTokens} every
 * {@code replenishPeriodSeconds}.
 *
 * <p>Scope: a {@code null} client means "any client", a {@code null} service means "any service".
 * At least one of them must be set; the global default policy is application configuration.
 * The scope is fixed at creation because changing it would turn the row into a different policy.
 */
@Entity
@Table(name = "rate_limit_configs")
public class RateLimitConfig extends UuidEntity {

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "client_id", updatable = false)
    private Client client;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "service_id", updatable = false)
    private BackendService service;

    @Min(MIN_BURST_CAPACITY)
    @Max(MAX_BURST_CAPACITY)
    @Column(name = "burst_capacity", nullable = false)
    private int burstCapacity;

    @Min(MIN_REPLENISH_TOKENS)
    @Max(MAX_REPLENISH_TOKENS)
    @Column(name = "replenish_tokens", nullable = false)
    private int replenishTokens;

    @Min(MIN_REPLENISH_PERIOD_SECONDS)
    @Max(MAX_REPLENISH_PERIOD_SECONDS)
    @Column(name = "replenish_period_seconds", nullable = false)
    private int replenishPeriodSeconds;

    @Column(name = "enabled", nullable = false)
    private boolean enabled = true;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** Required by JPA. */
    protected RateLimitConfig() {
    }

    /**
     * @throws IllegalArgumentException if both client and service are {@code null}
     */
    public RateLimitConfig(Client client, BackendService service,
                           int burstCapacity, int replenishTokens, int replenishPeriodSeconds) {
        if (client == null && service == null) {
            throw new IllegalArgumentException(
                    "A rate-limit policy must target a client, a service, or both; the global default is configuration");
        }
        this.client = client;
        this.service = service;
        changeLimits(burstCapacity, replenishTokens, replenishPeriodSeconds);
    }

    public void changeLimits(int burstCapacity, int replenishTokens, int replenishPeriodSeconds) {
        this.burstCapacity = burstCapacity;
        this.replenishTokens = replenishTokens;
        this.replenishPeriodSeconds = replenishPeriodSeconds;
    }

    public void enable() {
        this.enabled = true;
    }

    public void disable() {
        this.enabled = false;
    }

    public Client getClient() {
        return client;
    }

    public BackendService getService() {
        return service;
    }

    public int getBurstCapacity() {
        return burstCapacity;
    }

    public int getReplenishTokens() {
        return replenishTokens;
    }

    public int getReplenishPeriodSeconds() {
        return replenishPeriodSeconds;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public long getVersion() {
        return version;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
