package com.richasingh.apigateway.admin.adminuser;

import com.richasingh.apigateway.admin.shared.persistence.UuidEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

/**
 * An administrator of the control plane.
 *
 * <p>The username is normalised to lower case on creation, which makes the database unique constraint
 * case-insensitive.
 *
 * <p>Login lockout is decided by a Redis counter (see {@code LoginAttemptService}); the
 * {@code failed_login_attempts} and {@code locked_until} columns are a lasting record of the most recent
 * lockout, written by {@link #recordLockout(int, Instant)} and cleared by a successful login.
 */
@Entity
@Table(name = "admin_users")
public class AdminUser extends UuidEntity {

    /** Same rule as the database constraint {@code ck_admin_users_username_format}. */
    public static final String USERNAME_PATTERN = "^[a-z0-9._-]{3,50}$";

    @NotBlank
    @Pattern(regexp = USERNAME_PATTERN)
    @Column(name = "username", nullable = false, updatable = false, length = 50)
    private String username;

    @NotBlank
    @Size(max = 100)
    @Column(name = "password_hash", nullable = false, length = 100)
    private String passwordHash;

    @NotNull
    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 20)
    private AdminRole role;

    @Column(name = "enabled", nullable = false)
    private boolean enabled = true;

    @PositiveOrZero
    @Column(name = "failed_login_attempts", nullable = false)
    private int failedLoginAttempts;

    @Column(name = "locked_until")
    private Instant lockedUntil;

    @Column(name = "last_login_at")
    private Instant lastLoginAt;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** Required by JPA. */
    protected AdminUser() {
    }

    /**
     * @param username     login name; normalised to lower case
     * @param passwordHash an already computed BCrypt hash (never a plaintext password)
     * @param role         the administrator's role
     */
    public AdminUser(String username, String passwordHash, AdminRole role) {
        this.username = normalizeUsername(username);
        this.passwordHash = Objects.requireNonNull(passwordHash, "passwordHash must not be null");
        this.role = Objects.requireNonNull(role, "role must not be null");
    }

    /**
     * Normalises a username for storage and lookup, so "Admin" and "admin" are the same account.
     */
    public static String normalizeUsername(String username) {
        Objects.requireNonNull(username, "username must not be null");
        return username.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Records a successful login and clears the lockout record.
     */
    public void recordSuccessfulLogin(Instant loginTime) {
        this.lastLoginAt = Objects.requireNonNull(loginTime, "loginTime must not be null");
        this.failedLoginAttempts = 0;
        this.lockedUntil = null;
    }

    /**
     * Records that the account was locked after repeated failed logins.
     *
     * @param failedAttempts number of failed attempts that caused the lockout
     * @param lockedUntil    when the lockout ends
     */
    public void recordLockout(int failedAttempts, Instant lockedUntil) {
        if (failedAttempts < 0) {
            throw new IllegalArgumentException("failedAttempts must not be negative");
        }
        this.failedLoginAttempts = failedAttempts;
        this.lockedUntil = Objects.requireNonNull(lockedUntil, "lockedUntil must not be null");
    }

    public String getUsername() {
        return username;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public AdminRole getRole() {
        return role;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int getFailedLoginAttempts() {
        return failedLoginAttempts;
    }

    public Instant getLockedUntil() {
        return lockedUntil;
    }

    public Instant getLastLoginAt() {
        return lastLoginAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
