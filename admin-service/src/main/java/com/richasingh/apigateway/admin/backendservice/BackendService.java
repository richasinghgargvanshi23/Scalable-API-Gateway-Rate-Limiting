package com.richasingh.apigateway.admin.backendservice;

import com.richasingh.apigateway.admin.shared.persistence.UuidEntity;
import com.richasingh.apigateway.common.model.RateLimitFailMode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Objects;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

/**
 * A backend service behind the gateway, together with its route settings.
 *
 * <p>The validation rules mirror the database CHECK constraints so that invalid data is rejected with a
 * clear message before any SQL is sent; the database constraints remain the final guarantee. The full SSRF
 * policy for {@code targetUri} is applied by the admin API before saving (Phase 5) and again by the gateway.
 */
@Entity
@Table(name = "backend_services")
public class BackendService extends UuidEntity {

    public static final String ROUTE_ID_PATTERN = "^[a-z0-9][a-z0-9-]{0,63}$";
    public static final String PATH_PREFIX_PATTERN = "^(/[a-z0-9][a-z0-9._-]*)+$";
    public static final String TARGET_URI_PATTERN = "^(?i)https?://[^/?#\\s]+.*$";

    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 2_000;
    public static final int DEFAULT_RESPONSE_TIMEOUT_MS = 5_000;

    @NotBlank
    @Size(max = 100)
    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @NotNull
    @Pattern(regexp = ROUTE_ID_PATTERN)
    @Column(name = "route_id", nullable = false, updatable = false, length = 64)
    private String routeId;

    @NotNull
    @Size(max = 200)
    @Pattern(regexp = PATH_PREFIX_PATTERN)
    @Column(name = "path_prefix", nullable = false, length = 200)
    private String pathPrefix;

    @NotNull
    @Size(max = 500)
    @Pattern(regexp = TARGET_URI_PATTERN)
    @Column(name = "target_uri", nullable = false, length = 500)
    private String targetUri;

    @Min(0)
    @Max(10)
    @Column(name = "strip_prefix", nullable = false)
    private short stripPrefix;

    @Min(100)
    @Max(30_000)
    @Column(name = "connect_timeout_ms", nullable = false)
    private int connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;

    @Min(100)
    @Max(120_000)
    @Column(name = "response_timeout_ms", nullable = false)
    private int responseTimeoutMs = DEFAULT_RESPONSE_TIMEOUT_MS;

    @Column(name = "retry_enabled", nullable = false)
    private boolean retryEnabled = true;

    @NotNull
    @Enumerated(EnumType.STRING)
    @Column(name = "rate_limit_fail_mode", nullable = false, length = 10)
    private RateLimitFailMode rateLimitFailMode = RateLimitFailMode.OPEN;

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
    protected BackendService() {
    }

    /**
     * Creates a service with default timeouts, retries enabled, fail-open rate limiting and no prefix stripping.
     */
    public BackendService(String name, String routeId, String pathPrefix, String targetUri) {
        this.name = Objects.requireNonNull(name, "name must not be null").trim();
        this.routeId = Objects.requireNonNull(routeId, "routeId must not be null");
        changeRouting(pathPrefix, targetUri, (short) 0);
    }

    public void rename(String name) {
        this.name = Objects.requireNonNull(name, "name must not be null").trim();
    }

    public void changeRouting(String pathPrefix, String targetUri, short stripPrefix) {
        this.pathPrefix = Objects.requireNonNull(pathPrefix, "pathPrefix must not be null");
        this.targetUri = Objects.requireNonNull(targetUri, "targetUri must not be null");
        this.stripPrefix = stripPrefix;
    }

    public void changeTimeouts(int connectTimeoutMs, int responseTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
        this.responseTimeoutMs = responseTimeoutMs;
    }

    public void changeResilience(boolean retryEnabled, RateLimitFailMode rateLimitFailMode) {
        this.retryEnabled = retryEnabled;
        this.rateLimitFailMode = Objects.requireNonNull(rateLimitFailMode, "rateLimitFailMode must not be null");
    }

    public void enable() {
        this.enabled = true;
    }

    public void disable() {
        this.enabled = false;
    }

    public String getName() {
        return name;
    }

    public String getRouteId() {
        return routeId;
    }

    public String getPathPrefix() {
        return pathPrefix;
    }

    public String getTargetUri() {
        return targetUri;
    }

    public short getStripPrefix() {
        return stripPrefix;
    }

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public int getResponseTimeoutMs() {
        return responseTimeoutMs;
    }

    public boolean isRetryEnabled() {
        return retryEnabled;
    }

    public RateLimitFailMode getRateLimitFailMode() {
        return rateLimitFailMode;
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
