package com.richasingh.apigateway.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.common.event.ConfigChangeType;
import com.richasingh.apigateway.gateway.routing.GatewayIntegrationTestSupport;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * Two gateway instances sharing PostgreSQL and Redis, as in a scaled deployment (Phase 7).
 *
 * <ul>
 *   <li><b>Instance A</b> is the shared test context: it receives configuration events (layer 1).</li>
 *   <li><b>Instance B</b> is the packaged gateway jar of this build, started as a separate JVM process
 *       ({@link GatewayInstanceProcess}). It does <em>not</em> subscribe to events and has a 30 s cache TTL, so it can
 *       only learn about a change through the configuration version poll (layer 2), the path a gateway takes when
 *       it missed an event. Its failed-attempt throttle limit is 3, so the throttle shared through Redis can be
 *       observed.</li>
 * </ul>
 */
class GatewayMultiInstanceIT extends GatewayIntegrationTestSupport {

    private static final String LOOPBACK = "127.0.0.1";

    private static GatewayInstanceProcess instanceB;
    private static WebTestClient.Builder instanceBClient;

    private UUID clientId;
    private IssuedKey key;

    @BeforeAll
    static void startInstanceB() {
        instanceB = GatewayInstanceProcess.start("gateway-instance-b", Map.of(
                        "GATEWAY_R2DBC_URL", r2dbcUrl(),
                        "GATEWAY_DB_USERNAME", POSTGRES.getUsername(),
                        "GATEWAY_DB_PASSWORD", POSTGRES.getPassword(),
                        "REDIS_HOST", REDIS.getHost(),
                        "REDIS_PORT", Integer.toString(REDIS.getMappedPort(6379)),
                        "API_KEY_PEPPER", TEST_PEPPER,
                        "APIGW_SSRF_ALLOW_HTTP", "true",
                        "APIGW_SSRF_ALLOW_LOOPBACK", "true",
                        "APIGW_SSRF_ALLOWED_PORTS", allowedPorts()),
                List.of("--gateway.routing.refresh-interval=1h",
                        "--gateway.auth.cache-ttl=30s",
                        "--gateway.auth.negative-cache-ttl=30s",
                        "--gateway.auth.throttle.max-failures=3",
                        "--gateway.config-events.subscribe=false",
                        "--gateway.config-events.version-poll-interval=500ms",
                        "--gateway.config-events.missed-event-grace=300ms",
                        "--gateway.rate-limit.default-policy.enabled=false"));
        instanceBClient = WebTestClient.bindToServer().baseUrl(instanceB.baseUrl())
                .responseTimeout(Duration.ofSeconds(20));
    }

    @AfterAll
    static void stopInstanceB() {
        if (instanceB != null) {
            instanceB.close();
        }
    }

    @BeforeEach
    void ordersServiceOnBothInstances() {
        clearThrottle();
        givenRoutes(route("orders", "/api/orders", STUB.baseUrl()).strip(2));
        clientId = insertClient("multi-instance");
        key = issueKey(clientId);
        grant(clientId, "orders");
        // B learns about the new service through the version poll, like every change in these tests.
        publish(ConfigChangeType.ROUTES_CHANGED, null, null, null, null);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> onB(key.value()).expectStatus().isOk());
    }

    @AfterEach
    void clearThrottle() {
        redis.delete(AuthFailureThrottle.KEY_PREFIX + LOOPBACK).block(Duration.ofSeconds(5));
    }

    private WebTestClient.ResponseSpec onA(String apiKey) {
        return clientWithKey(apiKey).get().uri("/api/orders/echo").exchange();
    }

    private WebTestClient.ResponseSpec onB(String apiKey) {
        return instanceBClient.build().get().uri("/api/orders/echo").header("X-API-Key", apiKey).exchange();
    }

    @Test
    void bothInstancesAuthenticateTheSameKeyAndBothApplyARevocation() {
        onA(key.value()).expectStatus().isOk();
        onB(key.value()).expectStatus().isOk()
                .expectBody().jsonPath("$.headers['x-client-id']").isEqualTo(clientId.toString());

        revokeKeyInDatabase(key.id());
        publish(ConfigChangeType.API_KEY_REVOKED, clientId, null, key.id(), key.hash());

        // A through the event; B (no subscription, 30 s TTL) through the version poll.
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() -> onA(key.value()).expectStatus().isUnauthorized());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> onB(key.value()).expectStatus().isUnauthorized());
    }

    @Test
    void suspensionAndGrantRevocationReachBothInstances() {
        onA(key.value()).expectStatus().isOk();
        onB(key.value()).expectStatus().isOk();

        setClientStatus(clientId, "SUSPENDED");
        publish(ConfigChangeType.CLIENT_CHANGED, clientId, null, null, null);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            onA(key.value()).expectStatus().isForbidden();
            onB(key.value()).expectStatus().isForbidden();
        });

        setClientStatus(clientId, "ACTIVE");
        revokeGrant(clientId, "orders");
        publish(ConfigChangeType.CLIENT_CHANGED, clientId, null, null, null);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            onA(key.value()).expectStatus().isForbidden().expectBody().jsonPath("$.code").isEqualTo("FORBIDDEN");
            onB(key.value()).expectStatus().isForbidden().expectBody().jsonPath("$.code").isEqualTo("FORBIDDEN");
        });
    }

    @Test
    void failedAttemptsAreCountedAcrossInstancesAndThrottledPerAddress() {
        // A key B has already cached as valid keeps working while the address is throttled.
        onB(key.value()).expectStatus().isOk();
        IssuedKey notCachedOnB = issueKey(clientId);

        // Three failures on A (whose own limit is much higher) count against the shared per-address total.
        for (int i = 0; i < 3; i++) {
            onA("agw_" + Character.toString('D' + i).repeat(43)).expectStatus().isUnauthorized();
        }

        instanceBClient.build().get().uri("/api/orders/echo")
                .header("X-API-Key", "agw_" + "G".repeat(43))
                // Client-supplied forwarding headers do not change the address the throttle uses.
                .header("X-Forwarded-For", "198.51.100.77")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
                .expectHeader().value("Retry-After", value ->
                        assertThat(Integer.parseInt(value)).isBetween(1, 60))
                .expectBody()
                .jsonPath("$.code").isEqualTo("TOO_MANY_FAILED_ATTEMPTS")
                .jsonPath("$.status").isEqualTo(429);

        onB(notCachedOnB.value()).expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        onB(key.value()).expectStatus().isOk();

        clearThrottle();
        onB(notCachedOnB.value()).expectStatus().isOk();
    }

    // ----- Phase 8: one Redis quota for all instances -----

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private HttpResponse<String> call(String baseUrl) {
        try {
            return HTTP.send(HttpRequest.newBuilder(URI.create(baseUrl + "/api/orders/echo"))
                    .header("X-API-Key", key.value()).timeout(Duration.ofSeconds(20)).build(),
                    HttpResponse.BodyHandlers.ofString());
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String remaining(HttpResponse<?> response) {
        return response.headers().firstValue("X-RateLimit-Remaining").orElse(null);
    }

    @Test
    void bothInstancesShareOneRateLimitQuotaInRedis() throws Exception {
        insertPolicy(clientId, null, 6, 1, 3_600);
        // A reloads on the event; B has no subscription and reloads when its version poll sees the change.
        rateLimitsChanged(clientId, null);
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                assertThat(call(instanceB.baseUrl()).headers().firstValue("X-RateLimit-Limit")).contains("6"));
        deleteRateLimitBuckets();

        // Alternating instances: the count continues where the other instance left it.
        assertThat(remaining(call(gatewayUrl()))).isEqualTo("5");
        assertThat(remaining(call(instanceB.baseUrl()))).isEqualTo("4");
        assertThat(remaining(call(gatewayUrl()))).isEqualTo("3");
        deleteRateLimitBuckets();

        // 30 concurrent requests spread over both instances: exactly the burst of 6 passes.
        CountDownLatch start = new CountDownLatch(1);
        List<Integer> statuses = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < 30; i++) {
                String target = i % 2 == 0 ? gatewayUrl() : instanceB.baseUrl();
                results.add(pool.submit(() -> {
                    start.await();
                    return call(target).statusCode();
                }));
            }
            start.countDown();
            for (Future<Integer> result : results) {
                statuses.add(result.get());
            }
        }
        assertThat(statuses).filteredOn(status -> status == 200).hasSize(6);
        assertThat(statuses).filteredOn(status -> status == 429).hasSize(24);
        deleteAllPolicies();
        rateLimitsChanged(clientId, null);
    }
}
