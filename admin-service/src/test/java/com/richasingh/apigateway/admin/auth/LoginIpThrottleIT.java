package com.richasingh.apigateway.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.admin.security.AdminSecurityProperties;
import com.richasingh.apigateway.admin.support.AdminHttpClient;
import com.richasingh.apigateway.admin.support.PostgresContainerConfiguration;
import com.richasingh.apigateway.admin.support.RedisContainerConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration.BootstrapCredentials;
import com.richasingh.apigateway.admin.support.TestSecrets;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * The per-client-IP login throttle end to end, with a limit of 3 requests per minute. All requests come from
 * 127.0.0.1; a spoofed {@code X-Forwarded-For} header does not give a client a new budget.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresContainerConfiguration.class, RedisContainerConfiguration.class, SecurityTestConfiguration.class,
        LoginIpThrottleIT.SmallLimitConfiguration.class})
class LoginIpThrottleIT {

    private static final int LIMIT = 3;

    @LocalServerPort
    private int port;

    @Autowired private BootstrapCredentials bootstrap;
    @Autowired private StringRedisTemplate redis;
    @Autowired private JsonMapper json;

    private AdminHttpClient client;

    @BeforeEach
    void setUp() {
        client = new AdminHttpClient(port, json);
        redis.delete(LoginRateLimiter.key("127.0.0.1"));
    }

    @Test
    void requestsOverTheLimitGet429WithRetryAfterEvenWithTheCorrectPassword() {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < LIMIT; i++) {
            statuses.add(client.login(TestSecrets.username("ipt"), "wrong-password").statusCode());
        }
        HttpResponse<String> throttled = client.login(bootstrap.username(), bootstrap.password());

        assertThat(statuses).containsOnly(401);
        assertThat(throttled.statusCode()).isEqualTo(429);
        assertThat(client.body(throttled).has("accessToken")).isFalse();
        assertThat(client.body(throttled).get("detail").asString())
                .isEqualTo("Too many login requests. Try again later.");
        assertThat(Long.parseLong(throttled.headers().firstValue("Retry-After").orElseThrow())).isBetween(1L, 60L);
        // The throttled request reserved no attempt for its username.
        assertThat(redis.hasKey(LoginAttemptService.key(bootstrap.username()))).isFalse();
    }

    @Test
    void forwardedHeadersDoNotGiveANewBudget() throws Exception {
        for (int i = 0; i < LIMIT; i++) {
            client.login(TestSecrets.username("ipf"), "wrong-password");
        }

        java.net.http.HttpRequest spoofed = java.net.http.HttpRequest
                .newBuilder(java.net.URI.create("http://localhost:" + port + "/api/v1/auth/login"))
                .header("Content-Type", "application/json")
                .header("X-Forwarded-For", "198.51.100.77")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(
                        client.loginBody(bootstrap.username(), bootstrap.password())))
                .build();
        HttpResponse<String> response = java.net.http.HttpClient.newHttpClient()
                .send(spoofed, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(429);
        assertThat(redis.hasKey(LoginRateLimiter.KEY_PREFIX + "v4:198.51.100.77")).isFalse();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SmallLimitConfiguration {

        @Bean
        @Primary
        LoginRateLimiter smallLoginRateLimiter(StringRedisTemplate redis, AdminSecurityProperties properties) {
            AdminSecurityProperties.Login login = properties.login();
            return new LoginRateLimiter(redis, new AdminSecurityProperties(properties.jwt(), properties.lockout(),
                    properties.passwordHash(), new AdminSecurityProperties.Login(LIMIT, Duration.ofMinutes(1),
                            login.maxConcurrentPasswordChecks(), login.permitWait(), login.capacityRetryAfter(),
                            login.maxRequestSize())));
        }
    }
}
