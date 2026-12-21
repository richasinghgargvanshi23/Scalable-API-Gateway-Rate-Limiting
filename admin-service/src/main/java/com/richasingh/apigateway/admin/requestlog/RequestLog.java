package com.richasingh.apigateway.admin.requestlog;

import com.richasingh.apigateway.common.model.RequestOutcome;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.Immutable;

/**
 * Read-only view of one gateway request log row.
 *
 * <p>Rows are written in batches by gateway-service over R2DBC; the admin service only reads them, which
 * {@link Immutable} enforces (Hibernate never issues UPDATEs for this entity). There are deliberately no
 * associations to clients or services: the table has no foreign keys (see migration V7).
 */
@Entity
@Immutable
@Table(name = "request_logs")
public class RequestLog {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private Long id;

    @Column(name = "request_id", nullable = false)
    private UUID requestId;

    @Column(name = "client_id")
    private UUID clientId;

    @Column(name = "api_key_id")
    private UUID apiKeyId;

    @Column(name = "service_id")
    private UUID serviceId;

    @Column(name = "route_id", length = 64)
    private String routeId;

    @Column(name = "method", nullable = false, length = 10)
    private String method;

    @Column(name = "path", nullable = false, length = 2048)
    private String path;

    @Column(name = "status_code", nullable = false)
    private short statusCode;

    @Enumerated(EnumType.STRING)
    @Column(name = "outcome", nullable = false, length = 32)
    private RequestOutcome outcome;

    @Column(name = "latency_ms", nullable = false)
    private int latencyMs;

    @Column(name = "rate_limit_degraded", nullable = false)
    private boolean rateLimitDegraded;

    /** PostgreSQL INET, read as its text form (e.g. {@code 203.0.113.7}). */
    @Column(name = "client_ip", columnDefinition = "inet")
    private String clientIp;

    @Column(name = "gateway_instance", nullable = false, length = 64)
    private String gatewayInstance;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    /** Required by JPA. */
    protected RequestLog() {
    }

    public Long getId() {
        return id;
    }

    public UUID getRequestId() {
        return requestId;
    }

    public UUID getClientId() {
        return clientId;
    }

    public UUID getApiKeyId() {
        return apiKeyId;
    }

    public UUID getServiceId() {
        return serviceId;
    }

    public String getRouteId() {
        return routeId;
    }

    public String getMethod() {
        return method;
    }

    public String getPath() {
        return path;
    }

    public short getStatusCode() {
        return statusCode;
    }

    public RequestOutcome getOutcome() {
        return outcome;
    }

    public int getLatencyMs() {
        return latencyMs;
    }

    public boolean isRateLimitDegraded() {
        return rateLimitDegraded;
    }

    public String getClientIp() {
        return clientIp;
    }

    public String getGatewayInstance() {
        return gatewayInstance;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof RequestLog that)) {
            return false;
        }
        return id != null && id.equals(that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
