package com.richasingh.apigateway.admin.access;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ClientServiceAccessRepository extends JpaRepository<ClientServiceAccess, ClientServiceAccessId> {

    /** Served by the primary key index (client_id is its leading column). */
    List<ClientServiceAccess> findAllById_ClientId(UUID clientId);

    /** Served by the index {@code ix_client_service_access_service_id}. */
    List<ClientServiceAccess> findAllById_ServiceId(UUID serviceId);
}
