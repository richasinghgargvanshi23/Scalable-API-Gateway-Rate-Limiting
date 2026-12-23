package com.richasingh.apigateway.admin.ratelimit;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RateLimitConfigRepository extends JpaRepository<RateLimitConfig, UUID> {

    Optional<RateLimitConfig> findByClient_IdAndService_Id(UUID clientId, UUID serviceId);

    Optional<RateLimitConfig> findByClient_IdAndServiceIsNull(UUID clientId);

    Optional<RateLimitConfig> findByClientIsNullAndService_Id(UUID serviceId);

    /**
     * Finds the policy with exactly this scope ({@code null} = "any").
     *
     * <p>Separate derived queries are used instead of one JPQL query with {@code :param IS NULL} checks,
     * because PostgreSQL cannot infer the type of an untyped null parameter in such expressions.
     *
     * @throws IllegalArgumentException if both ids are {@code null} (no such policy can exist)
     */
    default Optional<RateLimitConfig> findByScope(UUID clientId, UUID serviceId) {
        if (clientId != null && serviceId != null) {
            return findByClient_IdAndService_Id(clientId, serviceId);
        }
        if (clientId != null) {
            return findByClient_IdAndServiceIsNull(clientId);
        }
        if (serviceId != null) {
            return findByClientIsNullAndService_Id(serviceId);
        }
        throw new IllegalArgumentException("A rate-limit policy scope needs a client id, a service id, or both");
    }

    /** Every policy that names this client (with or without a service). */
    Page<RateLimitConfig> findAllByClient_Id(UUID clientId, Pageable pageable);

    /** Every policy that names this service (with or without a client). */
    Page<RateLimitConfig> findAllByService_Id(UUID serviceId, Pageable pageable);

    Page<RateLimitConfig> findAllByClient_IdAndService_Id(UUID clientId, UUID serviceId, Pageable pageable);
}
