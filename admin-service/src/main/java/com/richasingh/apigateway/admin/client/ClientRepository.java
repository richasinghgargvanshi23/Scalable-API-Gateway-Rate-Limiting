package com.richasingh.apigateway.admin.client;

import com.richasingh.apigateway.common.model.ClientStatus;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ClientRepository extends JpaRepository<Client, UUID> {

    /** Case-insensitive; served by the unique index {@code uk_clients_name_lower}. */
    Optional<Client> findByNameIgnoreCase(String name);

    boolean existsByNameIgnoreCase(String name);

    Page<Client> findAllByStatus(ClientStatus status, Pageable pageable);
}
