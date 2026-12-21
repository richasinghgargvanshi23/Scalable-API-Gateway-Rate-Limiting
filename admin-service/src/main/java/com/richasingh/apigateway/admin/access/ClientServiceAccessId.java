package com.richasingh.apigateway.admin.access;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import java.io.Serializable;
import java.util.Objects;
import java.util.UUID;

/**
 * Composite primary key of {@link ClientServiceAccess}: (client_id, service_id).
 */
@Embeddable
public class ClientServiceAccessId implements Serializable {

    @Column(name = "client_id", nullable = false, updatable = false)
    private UUID clientId;

    @Column(name = "service_id", nullable = false, updatable = false)
    private UUID serviceId;

    /** Required by JPA. */
    protected ClientServiceAccessId() {
    }

    public ClientServiceAccessId(UUID clientId, UUID serviceId) {
        this.clientId = Objects.requireNonNull(clientId, "clientId must not be null");
        this.serviceId = Objects.requireNonNull(serviceId, "serviceId must not be null");
    }

    public UUID getClientId() {
        return clientId;
    }

    public UUID getServiceId() {
        return serviceId;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ClientServiceAccessId that)) {
            return false;
        }
        return Objects.equals(clientId, that.clientId) && Objects.equals(serviceId, that.serviceId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(clientId, serviceId);
    }

    @Override
    public String toString() {
        return "ClientServiceAccessId[clientId=" + clientId + ", serviceId=" + serviceId + "]";
    }
}
