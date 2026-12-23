package com.richasingh.apigateway.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.admin.support.AdminHttpClient;
import com.richasingh.apigateway.admin.support.PostgresContainerConfiguration;
import com.richasingh.apigateway.admin.support.RedisContainerConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration.BootstrapCredentials;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * Decision A: when Redis is unavailable, login fails closed with 503 instead of skipping brute-force protection.
 *
 * <p>This test stops the Redis container, so its application context is discarded afterwards.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresContainerConfiguration.class, RedisContainerConfiguration.class, SecurityTestConfiguration.class})
@DirtiesContext
class RedisUnavailableLoginIT {

    @LocalServerPort
    private int port;

    @Autowired private BootstrapCredentials bootstrap;
    @Autowired private JsonMapper json;

    @Autowired
    @Qualifier("redisContainer")
    private GenericContainer<?> redisContainer;

    @Test
    void loginFailsClosedWhileRedisIsDown() {
        AdminHttpClient client = new AdminHttpClient(port, json);
        // Redis up: the client connection is established and login works.
        assertThat(client.login(bootstrap.username(), bootstrap.password()).statusCode()).isEqualTo(200);

        redisContainer.stop();

        long start = System.nanoTime();
        HttpResponse<String> correct = client.login(bootstrap.username(), bootstrap.password());
        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
        HttpResponse<String> wrong = client.login(bootstrap.username(), "wrong-password-value");

        assertThat(correct.statusCode()).isEqualTo(503);
        assertThat(client.body(correct).has("accessToken")).isFalse();
        assertThat(client.body(correct).get("detail").asString())
                .isEqualTo("Login is temporarily unavailable. Try again later.");
        // Not 401: a wrong password is not checked at all while failures cannot be counted.
        assertThat(wrong.statusCode()).isEqualTo(503);
        // The 2 s Redis command timeout applies, not the client's 60 s default.
        assertThat(elapsed).isLessThan(Duration.ofSeconds(15));
    }
}
