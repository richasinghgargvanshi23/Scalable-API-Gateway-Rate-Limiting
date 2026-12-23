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
 * batch costs one connection acquisition and one network exchange instead of one per row. Buffering, batching
 * and retries are done by {@link RequestLogWriter}.
 *
 * <p>Each batch runs in <b>one transaction</b> ({@link #executeInTransaction}): one commit, and so one synchronous
 * WAL flush, per batch instead of one per row. Without it every row is committed on its own, which the Phase 12
 * benchmarks measured as one commit per row and the limit of the request-log throughput (docs/performance.md).
 * A failed or cancelled batch (for example after the writer's insert timeout) is rolled back as a whole; retrying it
 * stays safe because rows whose {@code log_id} already exists are skipped, and a batch with a rejected row is
 * written row by row by the writer.
 */
@Repository
public class RequestLogRepository {

    /**
     * {@code ON CONFLICT (log_id) DO NOTHING}: a retried batch re-sends the same gateway-generated ids, and rows that
     * were already committed (for example when only the commit acknowledgement was lost) are skipped, not
     * duplicated. {@code request_id} takes no part in this: it is not unique.
     */
    static final String INSERT_SQL = """
            INSERT INTO request_logs (log_id, request_id, client_id, api_key_id, service_id, route_id, method, path,
                                      status_code, outcome, latency_ms, rate_limit_degraded, client_ip,
                                      gateway_instance, created_at)
            VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, CAST($13 AS inet), $14, $15)
            ON CONFLICT (log_id) DO NOTHING
            """;

    private final DatabaseClient databaseClient;

    public RequestLogRepository(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    /**
     * Inserts all entries in one batch.
     *
     * @return the number of rows actually inserted: fewer than the batch size when some ids already existed (0 for
     *     an empty batch, without touching the database)
     */
    public Mono<Long> insertAll(List<RequestLogEntry> entries) {
        Objects.requireNonNull(entries, "entries must not be null");
        if (entries.isEmpty()) {
            return Mono.just(0L);
        }
        List<RequestLogEntry> batch = List.copyOf(entries);
        return databaseClient.inConnection(connection -> executeInTransaction(connection, batch));
    }

    /**
     * Package-private for unit testing: the batch between {@code BEGIN} and {@code COMMIT}, rolled back on an error
     * or a cancellation, so the connection is never returned to the pool with a transaction still open.
     */
    static Mono<Long> executeInTransaction(Connection connection, List<RequestLogEntry> batch) {
        // The connection is the resource and BEGIN runs inside: a cancellation that arrives while BEGIN is still in
        // flight also rolls back (rolling back when no transaction was started is harmless).
        return Mono.usingWhen(
                Mono.just(connection),
                c -> Mono.from(c.beginTransaction()).then(Mono.defer(() -> executeBatch(c, batch))),
                Connection::commitTransaction,
                (c, failure) -> c.rollbackTransaction(),
                Connection::rollbackTransaction);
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
        statement.bind(0, entry.logId());
        statement.bind(1, entry.requestId());
        bindNullable(statement, 2, entry.clientId(), UUID.class);
        bindNullable(statement, 3, entry.apiKeyId(), UUID.class);
        bindNullable(statement, 4, entry.serviceId(), UUID.class);
        bindNullable(statement, 5, entry.routeId(), String.class);
        statement.bind(6, entry.method());
        statement.bind(7, entry.path());
        statement.bind(8, (short) entry.statusCode());
        statement.bind(9, entry.outcome().name());
        statement.bind(10, entry.latencyMs());
        statement.bind(11, entry.rateLimitDegraded());
        bindNullable(statement, 12, entry.clientIp(), String.class);
        statement.bind(13, entry.gatewayInstance());
        statement.bind(14, entry.createdAt());
    }

    private static <T> void bindNullable(Statement statement, int index, T value, Class<T> type) {
        if (value == null) {
            statement.bindNull(index, type);
        } else {
            statement.bind(index, value);
        }
    }
}
