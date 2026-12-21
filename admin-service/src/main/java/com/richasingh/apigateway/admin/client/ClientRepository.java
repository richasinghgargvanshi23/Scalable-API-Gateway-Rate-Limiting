package com.richasingh.apigateway.admin.client;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ClientRepository extends JpaRepository<Client, UUID> {

    /** Case-insensitive; served by the unique index {@code uk_clients_name_lower}. */
    Optional<Client> findByNameIgnoreCase(String name);

    boolean existsByNameIgnoreCase(String name);
}
