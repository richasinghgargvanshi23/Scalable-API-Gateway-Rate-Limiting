package com.richasingh.apigateway.admin.apikey;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ApiKeyRepository extends JpaRepository<ApiKey, UUID> {

    /** Served by the unique index {@code uk_api_keys_key_hash}. */
    Optional<ApiKey> findByKeyHash(String keyHash);

    /** Served by the index {@code ix_api_keys_client_id}. */
    List<ApiKey> findAllByClient_IdOrderByCreatedAtDesc(UUID clientId);

    /** A key only if it belongs to the given client, so one client's URL can never address another client's key. */
    Optional<ApiKey> findByIdAndClient_Id(UUID id, UUID clientId);
}
