package com.richasingh.apigateway.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.e2e.support.Http;
import com.richasingh.apigateway.e2e.support.RequestLogs;
import com.richasingh.apigateway.e2e.support.Scenario;
import com.richasingh.apigateway.e2e.support.StackTestBase;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/**
 * (8) Backend failures and the gateway's error handling: backend errors are passed through, a slow backend gives
 * 504 and an unreachable one 503, both as Problem Details; the gateways stay healthy and recover with the backend.
 */
@Order(8)
class BackendFailureE2E extends StackTestBase {

    private static Scenario scenario;

    @BeforeAll
    static void createService() {
        // Short timeouts and no retry, so each failure is one attempt (and the circuit breaker, which needs ten
        // calls in its window, stays closed).
        scenario = Scenario.create(admin, client, "fail", "connectTimeoutMs", 500, "responseTimeoutMs", 1000,
                "retryEnabled", false);
    }

    @AfterAll
    static void cleanUp() {
        if (!"healthy".equals(stack.health("demo-backend"))) {
            stack.startAndAwaitHealthy("demo-backend");
        }
        scenario.delete(admin);
    }

    @Test
    @Order(1)
    void backendErrorResponsesArePassedThroughUnchanged() {
        Http.Response error = Http.withKey(stack.nginxUrl() + scenario.path("/status/500"), scenario.key().value());
        Http.Response notFound = Http.withKey(stack.nginxUrl() + scenario.path("/status/404"),
                scenario.key().value());

        assertThat(error.status()).isEqualTo(500);
        assertThat(error.<Integer>json("$.status")).isEqualTo(500);
        assertThat(notFound.status()).isEqualTo(404);
        assertThat(notFound.<Integer>json("$.status")).isEqualTo(404);
    }

    @Test
    @Order(2)
    void aBackendSlowerThanTheResponseTimeoutGives504() {
        Http.Response slow = Http.withKey(stack.nginxUrl() + scenario.path("/delay/3000"), scenario.key().value());

        assertThat(slow.status()).isEqualTo(504);
        assertThat(slow.header("Content-Type")).hasValueSatisfying(t -> assertThat(t)
                .startsWith("application/problem+json"));
        assertThat(slow.<String>json("$.code")).isEqualTo("UPSTREAM_TIMEOUT");
    }

    @Test
    @Order(3)
    void aStoppedBackendGives503AndTheRouteRecoversWhenItReturns() {
        stack.stop("demo-backend");
        try {
            Http.Response down = Http.withKey(stack.nginxUrl() + scenario.path("/echo/down"), scenario.key().value());

            assertThat(down.status()).isEqualTo(503);
            assertThat(down.header("Content-Type")).hasValueSatisfying(t -> assertThat(t)
                    .startsWith("application/problem+json"));
            assertThat(down.<String>json("$.code")).isEqualTo("UPSTREAM_UNAVAILABLE");
            // A backend outage does not make the gateways or Nginx unhealthy.
            for (String service : List.of("gateway-1", "gateway-2", "nginx")) {
                assertThat(stack.health(service)).as(service).isEqualTo("healthy");
            }
        } finally {
            stack.startAndAwaitHealthy("demo-backend");
        }
        await("route works again").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(250)).until(() ->
                Http.withKey(stack.nginxUrl() + scenario.path("/echo/up"), scenario.key().value()).status() == 200);
    }

    @Test
    @Order(4)
    void eachFailureIsStoredWithItsOutcome() {
        List<String> outcomes = RequestLogs.awaitRows(stack, scenario.prefix(), row -> !row.path().endsWith("/ready")
                && !row.path().contains("/echo/up"), 4).stream()
                .map(row -> row.statusCode() + " " + row.outcome()).toList();

        assertThat(outcomes).containsExactlyInAnyOrder("500 UPSTREAM_ERROR", "404 UPSTREAM_CLIENT_ERROR",
                "504 UPSTREAM_TIMEOUT", "503 UPSTREAM_UNAVAILABLE");
    }
}
