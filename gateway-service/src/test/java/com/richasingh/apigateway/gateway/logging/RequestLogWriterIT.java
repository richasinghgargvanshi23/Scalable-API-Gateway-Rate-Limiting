package com.richasingh.apigateway.gateway.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.common.model.RequestOutcome;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryOptions;
import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.r2dbc.core.DatabaseClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import reactor.core.publisher.Mono;

/**
 * The writer with the real repository against PostgreSQL 18.7 (schema from the Flyway migrations, no Spring
 * context): batch sizes, graceful shutdown, a row the database rejects, and shutdown while the database is down.
 */
@Testcontainers
class RequestLogWriterIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18.7"));

    private static DatabaseClient databaseClient;

    private final List<Integer> batchSizes = Collections.synchronizedList(new ArrayList<>());
    private RequestLogWriter writer;

    @BeforeAll
    static void migrateSchemaAndConnect() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        databaseClient = DatabaseClient.create(connectionFactory(POSTGRES.getHost(), POSTGRES.getFirstMappedPort()));
    }

    private static ConnectionFactory connectionFactory(String host, int port) {
        return ConnectionFactories.get(ConnectionFactoryOptions.builder()
                .option(ConnectionFactoryOptions.DRIVER, "postgresql")
                .option(ConnectionFactoryOptions.HOST, host)
                .option(ConnectionFactoryOptions.PORT, port)
                .option(ConnectionFactoryOptions.DATABASE, POSTGRES.getDatabaseName())
                .option(ConnectionFactoryOptions.USER, POSTGRES.getUsername())
                .option(ConnectionFactoryOptions.PASSWORD, POSTGRES.getPassword())
                .option(ConnectionFactoryOptions.CONNECT_TIMEOUT, Duration.ofSeconds(1))
                .build());
    }

    @BeforeEach
    void emptyTable() throws SQLException {
        execute("TRUNCATE request_logs");
    }

    @AfterEach
    void stopWriter() {
        if (writer != null) {
            writer.stop();
        }
    }

    /** The real repository, recording the size of every statement it sends. */
    private RequestLogRepository countingRepository(DatabaseClient client) {
        return new RequestLogRepository(client) {
            @Override
            public Mono<Long> insertAll(List<RequestLogEntry> entries) {
                batchSizes.add(entries.size());
                return super.insertAll(entries);
            }
        };
    }

    private RequestLogBuffer start(RequestLogRepository repository, int batchSize, Duration flushInterval,
            Duration shutdownTimeout) {
        RequestLogProperties properties = new RequestLogProperties(true, "it-writer", 10_000, batchSize,
                flushInterval, Duration.ofSeconds(2), Duration.ofMillis(50), Duration.ofMillis(200), shutdownTimeout);
        RequestLogBuffer buffer = new RequestLogBuffer(properties.bufferCapacity());
        writer = new RequestLogWriter(repository, buffer, properties);
        writer.start();
        return buffer;
    }

    private void offer(RequestLogBuffer buffer, List<RequestLogEntry> entries) {
        entries.forEach(entry -> writer.recordBuffered(buffer.offer(entry)));
    }

    private static List<RequestLogEntry> entries(int count) {
        List<RequestLogEntry> entries = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            entries.add(entry(i, "203.0.113.1"));
        }
        return entries;
    }

    private static RequestLogEntry entry(int latency, String clientIp) {
        return new RequestLogEntry(Uuid7.next(), UUID.randomUUID(), null, null, null, null, "GET", "/w", 200,
                RequestOutcome.SUCCESS, latency, false, clientIp, "it-writer", Instant.now());
    }

    @Test
    void fullBatchesAreWrittenAtOnceAndTheRestAtShutdown() throws SQLException {
        // The timer would only fire after an hour: everything here is written by size or by the shutdown flush.
        RequestLogBuffer buffer = start(countingRepository(databaseClient), 500, Duration.ofHours(1),
                Duration.ofSeconds(10));

        offer(buffer, entries(1_234));
        await().atMost(Duration.ofSeconds(15)).until(() -> writer.written() >= 1_000);
        // Rows of a batch still in flight can already be visible: a multi-row statement is not all-or-nothing,
        // which is why retries rely on log_id and not on atomic batches.
        assertThat(rowCount()).isGreaterThanOrEqualTo(1_000);

        writer.stop();

        assertThat(rowCount()).isEqualTo(1_234);
        assertThat(distinctLogIds()).isEqualTo(1_234);
        assertThat(batchSizes.subList(0, 2)).containsExactly(500, 500);
        // The rest goes as one batch of 234. If shutdown cancelled it in flight, the same records are sent once more
        // and rows already stored are skipped by log_id: never a duplicate row.
        assertThat(batchSizes.subList(2, batchSizes.size())).isNotEmpty().containsOnly(234);
        assertThat(writer.written()).isEqualTo(1_234 - writer.duplicatesSkipped());
        assertThat(writer.unwrittenAtShutdown()).isZero();
    }

    @Test
    void aPartialBatchIsWrittenAfterTheFlushInterval() throws SQLException {
        RequestLogBuffer buffer = start(countingRepository(databaseClient), 500, Duration.ofMillis(200),
                Duration.ofSeconds(5));

        offer(buffer, entries(7));

        await().atMost(Duration.ofSeconds(5)).until(() -> rowCount() == 7);
        assertThat(batchSizes).containsExactly(7);
    }

    @Test
    void aRowThePostgresqlRejectsIsDroppedAloneAndCounted() throws SQLException {
        RequestLogBuffer buffer = start(countingRepository(databaseClient), 3, Duration.ofMillis(100),
                Duration.ofSeconds(5));

        // Not an IP address: the CAST to inet fails with SQLState 22P02 for this row only.
        offer(buffer, List.of(entry(1, "203.0.113.1"), entry(2, "not-an-address"), entry(3, "2001:db8::7")));

        await().atMost(Duration.ofSeconds(10)).until(() -> writer.rejected() == 1 && rowCount() == 2);
        // Whether the driver committed the first row before the failing one is not relied upon: if it did, the row
        // retry skips it by log_id (counted as a duplicate skipped), so exactly two rows exist either way.
        assertThat(writer.written() + writer.duplicatesSkipped()).isEqualTo(2);
        assertThat(distinctLogIds()).isEqualTo(2);
        assertThat(batchSizes).containsExactly(3, 1, 1, 1);
    }

    @Test
    void shutdownWithTheDatabaseUnreachableEndsWithinTheTimeoutAndCountsTheLostRecords() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        DatabaseClient unreachable = DatabaseClient.create(connectionFactory("127.0.0.1", closedPort));
        RequestLogBuffer buffer = start(countingRepository(unreachable), 500, Duration.ofMillis(100),
                Duration.ofMillis(800));
        offer(buffer, entries(20));
        await().atMost(Duration.ofSeconds(5)).until(() -> writer.failedAttempts() > 0);

        long start = System.nanoTime();
        writer.stop();

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
        assertThat(writer.unwrittenAtShutdown()).isEqualTo(20);
        assertThat(writer.written()).isZero();
    }

    private static long rowCount() throws SQLException {
        return single("SELECT count(*) FROM request_logs");
    }

    private static long distinctLogIds() throws SQLException {
        return single("SELECT count(DISTINCT log_id) FROM request_logs");
    }

    private static long single(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getLong(1);
        }
    }

    private static void execute(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
