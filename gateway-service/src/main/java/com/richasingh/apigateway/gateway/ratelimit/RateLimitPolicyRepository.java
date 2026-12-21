package com.richasingh.apigateway.gateway.ratelimit;

import static com.richasingh.apigateway.gateway.shared.persistence.R2dbcRows.required;
import static com.richasingh.apigateway.gateway.shared.persistence.R2dbcRows.requiredInt;

import io.r2dbc.spi.Readable;
import java.util.UUID;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;

/**
 * Loads all enabled rate-limit policies (R2DBC). The gateway resolves the effective policy per request from
 * an in-memory copy (Phase 8), so this query is not on the request hot path.
 */
@Repository
public class RateLimitPolicyRepository {

    static final String FIND_ALL_ENABLED_SQL = """
            SELECT id, client_id, service_id, burst_capacity, replenish_tokens, replenish_period_seconds
            FROM rate_limit_configs
            WHERE enabled = TRUE
            """;

    private final DatabaseClient databaseClient;

    public RateLimitPolicyRepository(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    public Flux<RateLimitPolicyRecord> findAllEnabled() {
        return databaseClient.sql(FIND_ALL_ENABLED_SQL)
                .map(RateLimitPolicyRepository::toPolicy)
                .all();
    }

    static RateLimitPolicyRecord toPolicy(Readable row) {
        return new RateLimitPolicyRecord(
                required(row, "id", UUID.class),
                row.get("client_id", UUID.class),
                row.get("service_id", UUID.class),
                requiredInt(row, "burst_capacity"),
                requiredInt(row, "replenish_tokens"),
                requiredInt(row, "replenish_period_seconds"));
    }
}
