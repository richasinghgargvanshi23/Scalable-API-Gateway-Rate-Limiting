package com.richasingh.apigateway.gateway.routing;

import static com.richasingh.apigateway.gateway.shared.persistence.R2dbcRows.required;
import static com.richasingh.apigateway.gateway.shared.persistence.R2dbcRows.requiredBoolean;
import static com.richasingh.apigateway.gateway.shared.persistence.R2dbcRows.requiredInt;
import static com.richasingh.apigateway.gateway.shared.persistence.R2dbcRows.requiredSmallInt;

import com.richasingh.apigateway.common.model.RateLimitFailMode;
import io.r2dbc.spi.Readable;
import java.util.UUID;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;

/**
 * Loads the route settings of all enabled backend services (R2DBC).
 */
@Repository
public class BackendServiceDefinitionRepository {

    static final String FIND_ALL_ENABLED_SQL = """
            SELECT id, route_id, path_prefix, target_uri, strip_prefix,
                   connect_timeout_ms, response_timeout_ms, retry_enabled, rate_limit_fail_mode
            FROM backend_services
            WHERE enabled = TRUE
            ORDER BY path_prefix
            """;

    private final DatabaseClient databaseClient;

    public BackendServiceDefinitionRepository(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    public Flux<BackendServiceDefinition> findAllEnabled() {
        return databaseClient.sql(FIND_ALL_ENABLED_SQL)
                .map(BackendServiceDefinitionRepository::toDefinition)
                .all();
    }

    static BackendServiceDefinition toDefinition(Readable row) {
        return new BackendServiceDefinition(
                required(row, "id", UUID.class),
                required(row, "route_id", String.class),
                required(row, "path_prefix", String.class),
                required(row, "target_uri", String.class),
                requiredSmallInt(row, "strip_prefix"),
                requiredInt(row, "connect_timeout_ms"),
                requiredInt(row, "response_timeout_ms"),
                requiredBoolean(row, "retry_enabled"),
                RateLimitFailMode.valueOf(required(row, "rate_limit_fail_mode", String.class)));
    }
}
