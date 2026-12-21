package com.richasingh.apigateway.admin.client;

import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.shared.persistence.UuidEntity;
import com.richasingh.apigateway.common.model.ClientStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Objects;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

/**
 * A consumer of the gateway. A client owns API keys, access grants and optional rate-limit policies.
 */
@Entity
@Table(name = "clients")
public class Client extends UuidEntity {

    @NotBlank
    @Size(max = 100)
    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @Size(max = 500)
    @Column(name = "description", length = 500)
    private String description;

    @Email
    @Size(max = 254)
    @Column(name = "contact_email", length = 254)
    private String contactEmail;

    @NotNull
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private ClientStatus status = ClientStatus.ACTIVE;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "created_by", updatable = false)
    private AdminUser createdBy;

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
    protected Client() {
    }

    /**
     * @param createdBy the administrator creating the client; may be {@code null} (e.g. system bootstrap)
     */
    public Client(String name, String description, String contactEmail, AdminUser createdBy) {
        updateDetails(name, description, contactEmail);
        this.createdBy = createdBy;
    }

    /**
     * Replaces the descriptive details of the client. Blank optional values are stored as {@code null}.
     */
    public void updateDetails(String name, String description, String contactEmail) {
        this.name = Objects.requireNonNull(name, "name must not be null").trim();
        this.description = blankToNull(description);
        this.contactEmail = blankToNull(contactEmail);
    }

    /** Blocks every request of this client. Idempotent. */
    public void suspend() {
        this.status = ClientStatus.SUSPENDED;
    }

    /** Re-enables a suspended client. Idempotent. */
    public void activate() {
        this.status = ClientStatus.ACTIVE;
    }

    public boolean isActive() {
        return status == ClientStatus.ACTIVE;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    public String getName() {
        return name;
    }

    public String getDescription() {
        return description;
    }

    public String getContactEmail() {
        return contactEmail;
    }

    public ClientStatus getStatus() {
        return status;
    }

    public AdminUser getCreatedBy() {
        return createdBy;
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
