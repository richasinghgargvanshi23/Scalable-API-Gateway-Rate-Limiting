package com.richasingh.apigateway.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.test.StepVerifier;

/**
 * The gateway application context starts, its R2DBC access is pooled, and its non-blocking clients can reach
 * real PostgreSQL (R2DBC) and Redis (reactive Lettuce) instances.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class GatewayApplicationIT {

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
    void reactiveRedisConnectionReachesRedis() {
        StepVerifier.create(redisTemplate.execute(connection -> connection.ping()).next())
                .assertNext(reply -> assertThat(reply).isEqualToIgnoringCase("PONG"))
                .verifyComplete();
    }
}
