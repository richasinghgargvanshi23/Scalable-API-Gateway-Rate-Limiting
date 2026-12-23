package com.richasingh.apigateway.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.gateway.routing.GatewayIntegrationTestSupport;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.test.StepVerifier;

/**
 * The gateway application context starts with its production configuration (real DNS resolver, API-key
 * authentication), its R2DBC access is pooled, and its non-blocking clients can reach real PostgreSQL (R2DBC) and
 * Redis (reactive Lettuce) instances.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"gateway.auth.api-key-pepper=" + GatewayIntegrationTestSupport.TEST_PEPPER,
            "management.server.port=0",
            "gateway.management.token=" + GatewayIntegrationTestSupport.TEST_MANAGEMENT_TOKEN})
@Import(TestcontainersConfiguration.class)
class GatewayApplicationIT {

    @LocalServerPort
    private int port;

    @LocalManagementPort
    private int managementPort;

    @Autowired
    private DatabaseClient databaseClient;

    @Autowired
    private ConnectionFactory connectionFactory;

    @Autowired
    private ReactiveStringRedisTemplate redisTemplate;

    @Test
    void r2dbcConnectionReachesPostgres() {
        StepVerifier.create(databaseClient.sql("SELECT 1 AS one")
                        .map(row -> row.get("one", Integer.class))
                        .one())
                .expectNext(1)
                .verifyComplete();
    }

    @Test
    void r2dbcConnectionsArePooled() {
        assertThat(connectionFactory).isInstanceOf(ConnectionPool.class);
    }

    @Test
    void anonymousRequestsAreRejectedAndHealthIsServedOnlyByTheManagementServer() {
        WebTestClient client = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port).build();
        WebTestClient management = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + managementPort).build();

        assertThat(managementPort).isNotEqualTo(port);
        client.get().uri("/anything").exchange().expectStatus().isUnauthorized();
        client.get().uri("/actuator/health").exchange().expectStatus().isNotFound();
        client.get().uri("/actuator/env").exchange().expectStatus().isNotFound();
        // This context's database has no schema, so routes and policies never load: the instance is live but
        // never ready, and the public probe still shows the status only.
        management.get().uri("/actuator/health/readiness").exchange().expectStatus().isEqualTo(503)
                .expectBody(String.class).isEqualTo("{\"status\":\"OUT_OF_SERVICE\"}");
        management.get().uri("/actuator/health/liveness").exchange().expectStatus().isOk()
                .expectBody(String.class).isEqualTo("{\"status\":\"UP\"}");
        // The overall health lists group names, so like every other endpoint it needs the management token.
        management.get().uri("/actuator/health").exchange().expectStatus().isUnauthorized();
        management.get().uri("/actuator/env").exchange().expectStatus().isUnauthorized();
    }

    @Test
    void reactiveRedisConnectionReachesRedis() {
        StepVerifier.create(redisTemplate.execute(connection -> connection.ping()).next())
                .assertNext(reply -> assertThat(reply).isEqualToIgnoringCase("PONG"))
                .verifyComplete();
    }
}
