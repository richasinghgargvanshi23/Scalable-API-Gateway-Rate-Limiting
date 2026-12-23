package com.richasingh.apigateway.admin.adminuser;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

public interface AdminUserRepository extends JpaRepository<AdminUser, UUID> {

    /**
     * @param username an already normalised username (see {@link AdminUser#normalizeUsername(String)})
     */
    Optional<AdminUser> findByUsername(String username);

    /**
     * Loads the administrator with a row lock ({@code SELECT ... FOR UPDATE}) until the transaction ends. Used
     * when writing the lockout record, so it cannot interleave with a concurrent successful login.
     *
     * @param username an already normalised username
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<AdminUser> findLockedByUsername(String username);

    boolean existsByUsername(String username);
}
