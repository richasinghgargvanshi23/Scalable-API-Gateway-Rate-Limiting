package com.richasingh.apigateway.admin.access;

import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.backendservice.BackendService;
import com.richasingh.apigateway.admin.client.Client;
import jakarta.persistence.Column;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.MapsId;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.Objects;
import org.hibernate.annotations.CreationTimestamp;
import org.springframework.data.domain.Persistable;

/**
 * Authorization grant: the client may call the backend service.
 *
 * <p>The identifier is assigned by the application (it is the pair of foreign keys), so Spring Data cannot
 * tell a new grant from an existing one by looking at the id. Implementing {@link Persistable} with a
 * transient "new" flag makes {@code save()} issue a single INSERT instead of a SELECT followed by an INSERT.
 */
@Entity
@Table(name = "client_service_access")
public class ClientServiceAccess implements Persistable<ClientServiceAccessId> {

    @EmbeddedId
    private ClientServiceAccessId id;

    @MapsId("clientId")
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "client_id", nullable = false, updatable = false)
    private Client client;

    @MapsId("serviceId")
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "service_id", nullable = false, updatable = false)
    private BackendService service;

    @CreationTimestamp
    @Column(name = "granted_at", nullable = false, updatable = false)
    private Instant grantedAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "granted_by", updatable = false)
    private AdminUser grantedBy;

    @Transient
    private boolean isNew = true;

    /** Required by JPA. */
    protected ClientServiceAccess() {
    }

    /**
     * @param client    a persisted client
     * @param service   a persisted backend service
     * @param grantedBy the administrator granting access; may be {@code null}
     */
    public ClientServiceAccess(Client client, BackendService service, AdminUser grantedBy) {
        this.client = Objects.requireNonNull(client, "client must not be null");
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.id = new ClientServiceAccessId(
                Objects.requireNonNull(client.getId(), "client must be persisted before granting access"),
                Objects.requireNonNull(service.getId(), "service must be persisted before granting access"));
        this.grantedBy = grantedBy;
    }

    @Override
    public ClientServiceAccessId getId() {
        return id;
    }

    @Override
    public boolean isNew() {
        return isNew;
    }

    @PostLoad
    @PostPersist
    void markNotNew() {
        this.isNew = false;
    }

    public Client getClient() {
        return client;
    }

    public BackendService getService() {
        return service;
    }

    public Instant getGrantedAt() {
        return grantedAt;
    }

    public AdminUser getGrantedBy() {
        return grantedBy;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ClientServiceAccess that)) {
            return false;
        }
        return id != null && id.equals(that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
