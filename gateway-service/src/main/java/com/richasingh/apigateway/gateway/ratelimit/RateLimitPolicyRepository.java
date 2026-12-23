package com.richasingh.apigateway.gateway.ratelimit;

import static com.richasingh.apigateway.gateway.shared.persistence.R2dbcRows.required;
import static com.richasingh.apigateway.gateway.shared.persistence.R2dbcRows.requiredInt;

import io.r2dbc.spi.Readable;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Loads all enabled rate-limit policies (R2DBC). The gateway resolves the effective policy per request from
 * an in-memory copy ({@link RateLimitPolicyStore}), so this query is not on the request hot path.
 */
@Repository
public class RateLimitPolicyRepository {

    static final String FIND_ALL_ENABLED_SQL = """
            SELECT id, client_id, service_id, burst_capacity, replenish_tokens, replenish_period_seconds
            FROM rate_limit_configs
            WHERE enabled = TRUE
            """;

    private static final Logger log = LoggerFactory.getLogger(RateLimitPolicyRepository.class);

    private final DatabaseClient databaseClient;

    public RateLimitPolicyRepository(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    /** A row that cannot be a policy (no scope, missing value) is skipped with a warning instead of failing all. */
    public Flux<RateLimitPolicyRecord> findAllEnabled() {
        return databaseClient.sql(FIND_ALL_ENABLED_SQL)
                .map(RateLimitPolicyRepository::toPolicyIfValid)
                .all()
                .flatMap(Mono::justOrEmpty);
    }

    static Optional<RateLimitPolicyRecord> toPolicyIfValid(Readable row) {
        try {
            return Optional.of(toPolicy(row));
        } catch (RuntimeException ex) {
            log.warn("Ignoring an unreadable rate-limit policy row: id={} ({})", row.get("id", UUID.class),
                    ex.getClass().getSimpleName());
            return Optional.empty();
        }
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
