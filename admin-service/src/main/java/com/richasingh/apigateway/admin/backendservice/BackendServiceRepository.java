package com.richasingh.apigateway.admin.backendservice;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface BackendServiceRepository extends JpaRepository<BackendService, UUID> {

    Optional<BackendService> findByRouteId(String routeId);

    boolean existsByPathPrefix(String pathPrefix);

    List<BackendService> findAllByEnabledTrueOrderByPathPrefixAsc();
}
