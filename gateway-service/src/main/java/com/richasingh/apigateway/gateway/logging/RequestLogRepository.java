package com.richasingh.apigateway.gateway.logging;

import io.r2dbc.spi.Connection;
import io.r2dbc.spi.Result;
import io.r2dbc.spi.Statement;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Batched, non-blocking inserts into {@code request_logs} (R2DBC).
 *
 * <p>A batch is sent as one parameterised statement with one binding per row ({@link Statement#add()}), so a
 * batch costs one connection acquisition and one network exchange instead of one per row. Buffering,
 * batching by size/time and overflow handling are implemented with the logging pipeline (Phase 9).
 *
 * <p>No explicit transaction is used and the design does not rely on all-or-nothing batch behaviour:
 * request logs are best-effort analytics, and {@link RequestLogEntry} validates every row before it is sent,
 * so constraint violations are not expected here.
 */
@Repository
public class RequestLogRepository {

    static final String INSERT_SQL = """
            INSERT INTO request_logs (request_id, client_id, api_key_id, service_id, route_id, method, path,
                                      status_code, outcome, latency_ms, rate_limit_degraded, client_ip,
                                      gateway_instance, created_at)
            VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, CAST($12 AS inet), $13, $14)
            """;

    private final DatabaseClient databaseClient;

    public RequestLogRepository(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    /**
     * Inserts all entries in one batch.
     *
     * @return the number of inserted rows (0 for an empty batch, without touching the database)
     */
    public Mono<Long> insertAll(List<RequestLogEntry> entries) {
        Objects.requireNonNull(entries, "entries must not be null");
        if (entries.isEmpty()) {
            return Mono.just(0L);
        }
        List<RequestLogEntry> batch = List.copyOf(entries);
        return databaseClient.inConnection(connection -> executeBatch(connection, batch));
    }

    /** Package-private for unit testing of the parameter binding. */
    static Mono<Long> executeBatch(Connection connection, List<RequestLogEntry> batch) {
        Statement statement = connection.createStatement(INSERT_SQL);
        for (int i = 0; i < batch.size(); i++) {
            if (i > 0) {
                statement.add();
            }
            bind(statement, batch.get(i));
        }
        return Flux.from(statement.execute())
                .flatMap(Result::getRowsUpdated)
                .reduce(0L, Long::sum);
    }

    private static void bind(Statement statement, RequestLogEntry entry) {
        statement.bind(0, entry.requestId());
        bindNullable(statement, 1, entry.clientId(), UUID.class);
        bindNullable(statement, 2, entry.apiKeyId(), UUID.class);
        bindNullable(statement, 3, entry.serviceId(), UUID.class);
        bindNullable(statement, 4, entry.routeId(), String.class);
        statement.bind(5, entry.method());
        statement.bind(6, entry.path());
        statement.bind(7, (short) entry.statusCode());
        statement.bind(8, entry.outcome().name());
        statement.bind(9, entry.latencyMs());
        statement.bind(10, entry.rateLimitDegraded());
        bindNullable(statement, 11, entry.clientIp(), String.class);
        statement.bind(12, entry.gatewayInstance());
        statement.bind(13, entry.createdAt());
    }

    private static <T> void bindNullable(Statement statement, int index, T value, Class<T> type) {
        if (value == null) {
            statement.bindNull(index, type);
        } else {
            statement.bind(index, value);
        }
    }
}
