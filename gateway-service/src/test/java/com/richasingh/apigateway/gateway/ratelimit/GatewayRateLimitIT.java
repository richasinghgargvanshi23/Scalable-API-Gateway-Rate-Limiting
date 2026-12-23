package com.richasingh.apigateway.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;

/**
 * Phase 8 over real HTTP: real gateway, real Redis 8.10.5 and PostgreSQL 18.7, stub backends.
 *
 * <p>Policies are written as admin-service writes them and announced with {@code RATE_LIMITS_CHANGED}. Every test
 * starts with no policies and no buckets; the shared test context has the default policy disabled, so requests
 * that match no stored policy are not limited (the default policy is tested by {@code GatewayDefaultRateLimitIT}).
 */
@ExtendWith(OutputCaptureExtension.class)
class GatewayRateLimitIT extends GatewayIntegrationTestSupport {

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private UUID clientA;
    private IssuedKey keyA;
    private UUID clientB;
    private IssuedKey keyB;

    @BeforeEach
    void routesClientsAndNoPolicies() {
        givenRoutes(route("limited", "/api/limited", STUB.baseUrl()).strip(2),
                route("other", "/api/other", STUB.baseUrl()).strip(2),
                route("strict", "/api/strict", STUB.baseUrl()).strip(2).failClosed());
        deleteAllPolicies();
        rateLimitsChanged(null, null);
        deleteRateLimitBuckets();
        redis.delete("apigw:auth-fail:127.0.0.1").block(Duration.ofSeconds(5));
        clientA = insertClient("rl-a");
        keyA = issueKey(clientA);
        clientB = insertClient("rl-b");
        keyB = issueKey(clientB);
        for (String route : List.of("limited", "other", "strict")) {
            grant(clientA, route);
            grant(clientB, route);
        }
        STUB.reset();
    }

    private HttpResponse<String> get(String path, String apiKey) {
        return get(path, apiKey, Map.of());
    }

    private HttpResponse<String> get(String path, String apiKey, Map<String, String> headers) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(gatewayUrl() + path))
                .timeout(Duration.ofSeconds(20));
        if (apiKey != null) {
            request.header("X-API-Key", apiKey);
        }
        headers.forEach(request::header);
        try {
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String header(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElse(null);
    }

    private static int limitOf(HttpResponse<?> response) {
        return Integer.parseInt(header(response, "X-RateLimit-Limit"));
    }

    // ----- Consumption, rejection and headers -----

    @Test
    void aClientGetsExactlyItsBurstThen429WithHeadersAndProblemDetails() {
        insertPolicy(clientA, null, 3, 1, 3_600);
        rateLimitsChanged(clientA, null);

        for (int remaining = 2; remaining >= 0; remaining--) {
            HttpResponse<String> response = get("/api/limited/echo/x", keyA.value());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(header(response, "X-RateLimit-Limit")).isEqualTo("3");
            assertThat(header(response, "X-RateLimit-Remaining")).isEqualTo(Integer.toString(remaining));
            // Seconds until the bucket is full again: one hour per missing token.
            assertThat(header(response, "X-RateLimit-Reset")).isEqualTo(Integer.toString((3 - remaining) * 3_600));
            assertThat(header(response, "Retry-After")).isNull();
        }

        HttpResponse<String> limited = get("/api/limited/echo/x", keyA.value());
        assertThat(limited.statusCode()).isEqualTo(429);
        assertThat(header(limited, "Content-Type")).startsWith("application/problem+json");
        assertThat(header(limited, "Retry-After")).isEqualTo("3600");
        assertThat(header(limited, "X-RateLimit-Limit")).isEqualTo("3");
        assertThat(header(limited, "X-RateLimit-Remaining")).isEqualTo("0");
        assertThat(header(limited, "X-RateLimit-Reset")).isEqualTo("10800");
        JsonNode body = json.readTree(limited.body());
        assertThat(body.path("status").asInt()).isEqualTo(429);
        assertThat(body.path("code").asString()).isEqualTo("RATE_LIMITED");
        // The request id is the same in the header and the body, as for every gateway error.
        assertThat(body.path("requestId").asString()).isEqualTo(header(limited, "X-Request-Id"));
        assertThat(limited.body()).doesNotContain(clientA.toString()).doesNotContain("apigw:rl");

        // The rejected request never reached the backend.
        assertThat(STUB.hits("echo")).isEqualTo(3);
    }

    @Test
    void aBackendsOwnRateLimitHeadersNeverReachTheClient() {
        insertPolicy(clientA, null, 5, 1, 3_600);
        rateLimitsChanged(clientA, null);

        HttpResponse<String> response = get("/api/limited/own-ratelimit-headers", keyA.value());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().allValues("X-RateLimit-Limit")).containsExactly("5");
        assertThat(response.headers().allValues("X-RateLimit-Remaining")).containsExactly("4");
    }

    @Test
    void tokensComeBackAtTheConfiguredRate() {
        insertPolicy(clientA, null, 1, 1, 1); // one token per second
        rateLimitsChanged(clientA, null);

        assertThat(get("/api/limited/echo/1", keyA.value()).statusCode()).isEqualTo(200);
        HttpResponse<String> limited = get("/api/limited/echo/2", keyA.value());
        assertThat(limited.statusCode()).isEqualTo(429);
        assertThat(header(limited, "Retry-After")).isEqualTo("1");

        await().atMost(Duration.ofSeconds(3)).pollInterval(Duration.ofMillis(100))
                .until(() -> get("/api/limited/echo/3", keyA.value()).statusCode() == 200);
    }

    // ----- Policy kinds and precedence -----

    @Test
    void theMostSpecificPolicyAppliesAndDeletingOrDisablingFallsBackToTheNext() {
        UUID limited = serviceId("limited");
        UUID specific = insertPolicy(clientA, limited, 2, 1, 3_600);
        UUID clientWide = insertPolicy(clientA, null, 4, 1, 3_600);
        insertPolicy(null, limited, 6, 1, 3_600);
        rateLimitsChanged(null, null);

        assertThat(limitOf(get("/api/limited/echo", keyA.value()))).isEqualTo(2);   // client + service
        assertThat(limitOf(get("/api/other/echo", keyA.value()))).isEqualTo(4);     // client, any service
        assertThat(limitOf(get("/api/limited/echo", keyB.value()))).isEqualTo(6);   // any client, this service
        assertThat(header(get("/api/other/echo", keyB.value()), "X-RateLimit-Limit")).isNull(); // nothing matches

        deletePolicy(specific);
        rateLimitsChanged(clientA, limited);
        HttpResponse<String> clientLevel = get("/api/limited/echo", keyA.value());
        assertThat(limitOf(clientLevel)).isEqualTo(4);
        // The client-wide bucket is shared: one token was already taken through /api/other.
        assertThat(header(clientLevel, "X-RateLimit-Remaining")).isEqualTo("2");

        setPolicyEnabled(clientWide, false);
        rateLimitsChanged(clientA, null);
        assertThat(limitOf(get("/api/limited/echo", keyA.value()))).isEqualTo(6);

        deleteAllPolicies();
        rateLimitsChanged(null, null);
        assertThat(header(get("/api/limited/echo", keyA.value()), "X-RateLimit-Limit")).isNull();
    }

    @Test
    void aServicePolicyGivesEveryClientItsOwnBucket() {
        insertPolicy(null, serviceId("limited"), 2, 1, 3_600);
        rateLimitsChanged(null, null);

        assertThat(get("/api/limited/echo", keyA.value()).statusCode()).isEqualTo(200);
        assertThat(get("/api/limited/echo", keyA.value()).statusCode()).isEqualTo(200);
        assertThat(get("/api/limited/echo", keyA.value()).statusCode()).isEqualTo(429);

        assertThat(get("/api/limited/echo", keyB.value()).statusCode()).isEqualTo(200);
        assertThat(get("/api/limited/echo", keyB.value()).statusCode()).isEqualTo(200);
        assertThat(get("/api/limited/echo", keyB.value()).statusCode()).isEqualTo(429);
        // Another service is not affected.
        assertThat(header(get("/api/other/echo", keyA.value()), "X-RateLimit-Limit")).isNull();
    }

    @Test
    void aClientPolicyIsOneBucketAcrossAllServicesOfTheClient() {
        insertPolicy(clientA, null, 3, 1, 3_600);
        rateLimitsChanged(clientA, null);

        assertThat(get("/api/limited/echo", keyA.value()).statusCode()).isEqualTo(200);
        assertThat(get("/api/other/echo", keyA.value()).statusCode()).isEqualTo(200);
        assertThat(get("/api/strict/echo", keyA.value()).statusCode()).isEqualTo(200);
        assertThat(get("/api/other/echo", keyA.value()).statusCode()).isEqualTo(429);
    }

    @Test
    void anUpdatedPolicyAppliesToTheExistingBucket() {
        UUID policy = insertPolicy(clientA, null, 10, 1, 3_600);
        rateLimitsChanged(clientA, null);
        assertThat(header(get("/api/limited/echo", keyA.value()), "X-RateLimit-Remaining")).isEqualTo("9");

        updatePolicy(policy, 3, 1, 3_600);
        rateLimitsChanged(clientA, null);

        // Nine tokens were left; the lowered capacity clamps them to three.
        HttpResponse<String> response = get("/api/limited/echo", keyA.value());
        assertThat(limitOf(response)).isEqualTo(3);
        assertThat(header(response, "X-RateLimit-Remaining")).isEqualTo("2");
    }

    // ----- Isolation between callers -----

    @Test
    void unauthenticatedRefusedAndSpoofedRequestsUseNoOtherClientsQuota() {
        insertPolicy(null, serviceId("limited"), 2, 1, 3_600);
        rateLimitsChanged(null, null);
        UUID clientWithoutGrant = insertClient("rl-nogrant");
        IssuedKey keyWithoutGrant = issueKey(clientWithoutGrant);

        for (int i = 0; i < 5; i++) {
            assertThat(get("/api/limited/echo", null).statusCode()).isEqualTo(401);
            assertThat(get("/api/limited/echo", "agw_" + "B".repeat(43)).statusCode()).isEqualTo(401);
            assertThat(get("/api/limited/echo", keyWithoutGrant.value()).statusCode()).isEqualTo(403);
        }
        // Client B claims to be client A: the claim is ignored, B uses its own bucket.
        assertThat(get("/api/limited/echo", keyB.value(), Map.of("X-Client-Id", clientA.toString())).statusCode())
                .isEqualTo(200);
        assertThat(get("/api/limited/echo", keyB.value(), Map.of("X-Client-Id", clientA.toString())).statusCode())
                .isEqualTo(200);
        assertThat(get("/api/limited/echo", keyB.value(), Map.of("X-Client-Id", clientA.toString())).statusCode())
                .isEqualTo(429);

        HttpResponse<String> first = get("/api/limited/echo", keyA.value());
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(header(first, "X-RateLimit-Remaining")).isEqualTo("1");
        assertThat(redis.keys("apigw:rl:*").collectList().block(Duration.ofSeconds(5))).hasSize(2);
    }

    // ----- Concurrency -----

    @Test
    void concurrentRequestsShareOneQuotaExactly() throws Exception {
        insertPolicy(clientA, null, 10, 1, 3_600);
        rateLimitsChanged(clientA, null);
        get("/api/other/echo", keyB.value()); // warm up the gateway's connection pool
        STUB.reset();

        CountDownLatch start = new CountDownLatch(1);
        List<HttpResponse<String>> responses = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<HttpResponse<String>>> results = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return get("/api/limited/echo/concurrent", keyA.value());
                }));
            }
            start.countDown();
            for (Future<HttpResponse<String>> result : results) {
                responses.add(result.get());
            }
        }

        assertThat(responses).filteredOn(response -> response.statusCode() == 200).hasSize(10)
                // Every allowed request went through the bucket.
                .allSatisfy(response -> assertThat(header(response, "X-RateLimit-Limit")).isEqualTo("10"));
        assertThat(responses).filteredOn(response -> response.statusCode() == 429).hasSize(30);
        // Each remaining count from 9 down to 0 was handed out exactly once.
        assertThat(responses).filteredOn(response -> response.statusCode() == 200)
                .extracting(response -> header(response, "X-RateLimit-Remaining"))
                .containsExactlyInAnyOrder("9", "8", "7", "6", "5", "4", "3", "2", "1", "0");
        assertThat(STUB.hits("echo")).isEqualTo(10);
    }

    // ----- Redis failure: fail-open, fail-closed, recovery -----

    @Test
    void whenRedisIsDownFailOpenServicesPassAndFailClosedServicesRefuseThenBothRecover(CapturedOutput output) {
        insertPolicy(clientA, null, 1_000, 1_000, 1);
        rateLimitsChanged(clientA, null);
        assertThat(header(get("/api/limited/echo", keyA.value()), "X-RateLimit-Limit")).isEqualTo("1000");
        assertThat(get("/api/strict/echo", keyA.value()).statusCode()).isEqualTo(200);

        pauseRedis();
        try {
            HttpResponse<String> open = get("/api/limited/echo/degraded", keyA.value());
            assertThat(open.statusCode()).isEqualTo(200);
            assertThat(header(open, "X-RateLimit-Limit")).isNull();
            assertThat(header(open, "X-RateLimit-Remaining")).isNull();

            HttpResponse<String> closed = get("/api/strict/echo", keyA.value());
            assertThat(closed.statusCode()).isEqualTo(503);
            assertThat(header(closed, "Retry-After")).isEqualTo("5");
            assertThat(json.readTree(closed.body()).path("code").asString()).isEqualTo("RATE_LIMIT_UNAVAILABLE");
            assertThat(json.readTree(closed.body()).path("requestId").asString())
                    .isEqualTo(header(closed, "X-Request-Id"));

            // After a few failures the circuit opens: requests no longer wait for the Redis timeout.
            for (int i = 0; i < 5; i++) {
                get("/api/strict/echo", keyA.value());
            }
            long start = System.nanoTime();
            assertThat(get("/api/strict/echo", keyA.value()).statusCode()).isEqualTo(503);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(190));
        } finally {
            unpauseRedis();
        }

        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(200)).untilAsserted(() -> {
            HttpResponse<String> recovered = get("/api/strict/echo", keyA.value());
            assertThat(recovered.statusCode()).isEqualTo(200);
            assertThat(header(recovered, "X-RateLimit-Limit")).isEqualTo("1000");
        });
        assertThat(header(get("/api/limited/echo", keyA.value()), "X-RateLimit-Limit")).isEqualTo("1000");

        assertThat(output.getOut()).contains("path=\"/api/limited/echo/degraded\"")
                .containsPattern("path=\"/api/limited/echo/degraded\" .*status=200 .*rateLimitDegraded=true")
                .containsPattern("path=\"/api/strict/echo\" .*status=503 outcome=RATE_LIMIT_UNAVAILABLE")
                .contains("Rate-limit Redis circuit opened")
                .contains("Rate limiting is available again");
        assertThat(output.getOut()).doesNotContain(keyA.value()).doesNotContain("apigw:rl:p:");
    }

    private static void pauseRedis() {
        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
    }

    private static void unpauseRedis() {
        REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
    }
}
