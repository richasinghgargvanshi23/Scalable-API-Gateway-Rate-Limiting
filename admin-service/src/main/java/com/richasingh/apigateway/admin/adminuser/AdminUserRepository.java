package com.richasingh.apigateway.admin.adminuser;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AdminUserRepository extends JpaRepository<AdminUser, UUID> {

    /**
     * @param username an already normalised username (see {@link AdminUser#normalizeUsername(String)})
     */
    Optional<AdminUser> findByUsername(String username);

    boolean existsByUsername(String username);
}
