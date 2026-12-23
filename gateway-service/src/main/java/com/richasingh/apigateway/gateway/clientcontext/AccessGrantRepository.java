package com.richasingh.apigateway.gateway.clientcontext;

import static com.richasingh.apigateway.gateway.shared.persistence.R2dbcRows.required;

import io.r2dbc.spi.Readable;
import java.util.Objects;
import java.util.UUID;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;

/**
 * Reads client-to-service access grants (R2DBC). The gateway caches each client's grants in memory
 * ({@code AccessGrantCache}) and evicts them when an access-change event arrives, so these queries are not run on
 * every request.
 */
@Repository
public class AccessGrantRepository {

    static final String FIND_ALL_SQL = "SELECT client_id, service_id FROM client_service_access";

    /**
     * The services a client may call right now: grants to disabled services are left out, so a disabled service is
     * refused even while a gateway still has it in its route table (defence in depth).
     */
    static final String FIND_CALLABLE_SERVICE_IDS_SQL = """
            SELECT a.service_id
            FROM client_service_access a
                     JOIN backend_services s ON s.id = a.service_id
            WHERE a.client_id = :clientId
              AND s.enabled
            """;

    private final DatabaseClient databaseClient;

    public AccessGrantRepository(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    public Flux<AccessGrant> findAll() {
        return databaseClient.sql(FIND_ALL_SQL)
                .map(AccessGrantRepository::toGrant)
                .all();
    }

    /** Ids of the enabled backend services the client has been granted (uses the primary-key index). */
    public Flux<UUID> findCallableServiceIds(UUID clientId) {
        Objects.requireNonNull(clientId, "clientId must not be null");
        return databaseClient.sql(FIND_CALLABLE_SERVICE_IDS_SQL)
                .bind("clientId", clientId)
                .map(row -> required(row, "service_id", UUID.class))
                .all();
    }

    static AccessGrant toGrant(Readable row) {
        return new AccessGrant(required(row, "client_id", UUID.class), required(row, "service_id", UUID.class));
    }
}
