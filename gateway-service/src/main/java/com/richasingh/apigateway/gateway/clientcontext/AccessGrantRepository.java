package com.richasingh.apigateway.gateway.clientcontext;

import static com.richasingh.apigateway.gateway.shared.persistence.R2dbcRows.required;

import io.r2dbc.spi.Readable;
import java.util.UUID;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;

/**
 * Loads all client-to-service access grants (R2DBC). The gateway keeps them in memory and reloads them when
 * an access-change event arrives, so this query is not on the request hot path.
 */
@Repository
public class AccessGrantRepository {

    static final String FIND_ALL_SQL = "SELECT client_id, service_id FROM client_service_access";

    private final DatabaseClient databaseClient;

    public AccessGrantRepository(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    public Flux<AccessGrant> findAll() {
        return databaseClient.sql(FIND_ALL_SQL)
                .map(AccessGrantRepository::toGrant)
                .all();
    }

    static AccessGrant toGrant(Readable row) {
        return new AccessGrant(required(row, "client_id", UUID.class), required(row, "service_id", UUID.class));
    }
}
