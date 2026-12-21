package com.richasingh.apigateway.gateway.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.common.model.ApiKeyStatus;
import com.richasingh.apigateway.common.model.ClientStatus;
import com.richasingh.apigateway.common.model.RateLimitFailMode;
import com.richasingh.apigateway.common.model.RequestOutcome;
import com.richasingh.apigateway.gateway.clientcontext.AccessGrant;
import com.richasingh.apigateway.gateway.clientcontext.AccessGrantRepository;
import com.richasingh.apigateway.gateway.clientcontext.ApiKeyCredentialRepository;
import com.richasingh.apigateway.gateway.logging.RequestLogEntry;
import com.richasingh.apigateway.gateway.logging.RequestLogRepository;
import com.richasingh.apigateway.gateway.ratelimit.RateLimitPolicyRepository;
import com.richasingh.apigateway.gateway.routing.BackendServiceDefinitionRepository;
import io.r2dbc.spi.ConnectionFactories;
import io.r2dbc.spi.ConnectionFactory;
import io.r2dbc.spi.ConnectionFactoryOptions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.r2dbc.core.DatabaseClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import reactor.test.StepVerifier;

/**
 * The gateway's R2DBC repositories against a real PostgreSQL 18 database whose schema is created by the
 * admin-service Flyway migrations (copied in as test resources). No Spring context is needed. Requires Docker.
 */
@Testcontainers
class GatewayPersistenceIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18.7"));

    private static final UUID CLIENT_ID = UUID.randomUUID();
    private static final UUID SUSPENDED_CLIENT_ID = UUID.randomUUID();
    private static final UUID SERVICE_ID = UUID.randomUUID();
    private static final String HASH = "0123456789abcdef".repeat(4);

    private static DatabaseClient databaseClient;

    @BeforeAll
    static void migrateSchemaAndConnect() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();

        ConnectionFactory connectionFactory = ConnectionFactories.get(ConnectionFactoryOptions.builder()
                .option(ConnectionFactoryOptions.DRIVER, "postgresql")
                .option(ConnectionFactoryOptions.HOST, POSTGRES.getHost())
                .option(ConnectionFactoryOptions.PORT, POSTGRES.getFirstMappedPort())
                .option(ConnectionFactoryOptions.DATABASE, POSTGRES.getDatabaseName())
                .option(ConnectionFactoryOptions.USER, POSTGRES.getUsername())
                .option(ConnectionFactoryOptions.PASSWORD, POSTGRES.getPassword())
                .build());
        databaseClient = DatabaseClient.create(connectionFactory);
    }

    @BeforeEach
    void resetData() throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement sql = connection.createStatement()) {
            sql.execute("TRUNCATE request_logs, client_service_access, rate_limit_configs, api_keys, "
                    + "backend_services, clients CASCADE");
            sql.execute("INSERT INTO clients (id, name) VALUES ('" + CLIENT_ID + "', 'Acme')");
            sql.execute("INSERT INTO clients (id, name, status) VALUES ('" + SUSPENDED_CLIENT_ID
                    + "', 'Suspended Co', 'SUSPENDED')");
            sql.execute("INSERT INTO api_keys (client_id, name, key_prefix, key_hash) VALUES ('"
                    + SUSPENDED_CLIENT_ID + "', 'ci', 'gk_abcd', '" + HASH + "')");
            sql.execute("INSERT INTO backend_services (id, name, route_id, path_prefix, target_uri, "
                    + "rate_limit_fail_mode) VALUES ('" + SERVICE_ID
                    + "', 'Orders', 'orders', '/api/orders', 'http://orders:8080', 'CLOSED')");
            sql.execute("INSERT INTO backend_services (name, route_id, path_prefix, target_uri, enabled) "
                    + "VALUES ('Old', 'old', '/api/old', 'http://old:8080', FALSE)");
            sql.execute("INSERT INTO client_service_access (client_id, service_id) VALUES ('"
                    + CLIENT_ID + "', '" + SERVICE_ID + "')");
            sql.execute("INSERT INTO rate_limit_configs (client_id, burst_capacity, replenish_tokens, "
                    + "replenish_period_seconds) VALUES ('" + CLIENT_ID + "', 100, 10, 1)");
        }
    }

    @Test
    void credentialLookupJoinsKeyAndClientState() {
        StepVerifier.create(new ApiKeyCredentialRepository(databaseClient).findByKeyHash(HASH))
                .assertNext(credential -> {
                    assertThat(credential.clientId()).isEqualTo(SUSPENDED_CLIENT_ID);
                    assertThat(credential.keyStatus()).isEqualTo(ApiKeyStatus.ACTIVE);
                    assertThat(credential.clientStatus()).isEqualTo(ClientStatus.SUSPENDED);
                    assertThat(credential.expiresAt()).isNull();
                })
                .verifyComplete();
    }

    @Test
    void unknownKeyHashGivesAnEmptyResult() {
        StepVerifier.create(new ApiKeyCredentialRepository(databaseClient).findByKeyHash("f".repeat(64)))
                .verifyComplete();
    }

    @Test
    void onlyEnabledServicesAreLoaded() {
        StepVerifier.create(new BackendServiceDefinitionRepository(databaseClient).findAllEnabled())
                .assertNext(definition -> {
                    assertThat(definition.serviceId()).isEqualTo(SERVICE_ID);
                    assertThat(definition.stripPrefix()).isZero();
                    assertThat(definition.rateLimitFailMode()).isEqualTo(RateLimitFailMode.CLOSED);
                })
                .verifyComplete();
    }

    @Test
    void accessGrantsAndPoliciesAreLoaded() {
        StepVerifier.create(new AccessGrantRepository(databaseClient).findAll())
                .expectNext(new AccessGrant(CLIENT_ID, SERVICE_ID))
                .verifyComplete();
        StepVerifier.create(new RateLimitPolicyRepository(databaseClient).findAllEnabled())
                .assertNext(policy -> {
                    assertThat(policy.clientId()).isEqualTo(CLIENT_ID);
                    assertThat(policy.serviceId()).isNull();
                    assertThat(policy.burstCapacity()).isEqualTo(100);
                })
                .verifyComplete();
    }

    @Test
    void requestLogBatchIsInsertedWithNullsAndInetAddresses() {
        Instant now = Instant.parse("2026-12-21T10:00:00Z");
        List<RequestLogEntry> batch = List.of(
                new RequestLogEntry(UUID.randomUUID(), CLIENT_ID, null, SERVICE_ID, "orders", "GET",
                        "/api/orders/1", 200, RequestOutcome.SUCCESS, 12, false, "203.0.113.7", "gateway-1", now),
                new RequestLogEntry(UUID.randomUUID(), null, null, null, null, "POST", "/nowhere", 404,
                        RequestOutcome.ROUTE_NOT_FOUND, 1, false, "2001:db8::1", "gateway-2", now),
                new RequestLogEntry(UUID.randomUUID(), null, null, null, null, "GET", "/x", 401,
                        RequestOutcome.AUTH_MISSING, 0, true, null, "gateway-1", now));

        StepVerifier.create(new RequestLogRepository(databaseClient).insertAll(batch))
                .expectNext(3L)
                .verifyComplete();

        StepVerifier.create(databaseClient.sql("SELECT host(client_ip) AS ip FROM request_logs WHERE status_code = 404")
                        .map(row -> row.get("ip", String.class))
                        .one())
                .expectNext("2001:db8::1")
                .verifyComplete();
    }
}
