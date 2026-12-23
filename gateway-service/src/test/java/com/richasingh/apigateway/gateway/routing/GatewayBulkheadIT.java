package com.richasingh.apigateway.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4JCircuitBreakerFactory;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4jBulkheadProvider;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.Disposable;
import tools.jackson.databind.JsonNode;

/**
 * The per-route concurrent-call limit (Resilience4j bulkhead) over real HTTP, in a gateway context of its own with
 * the limit set to 3 through the production property ({@code resilience4j.bulkhead.configs.default}, which
 * {@code GATEWAY_ROUTE_MAX_CONCURRENT_CALLS} feeds). Requests are kept in flight with the stub backend's
 * {@code /hold} endpoint, so the number of concurrent calls is exact, not timing-dependent.
 *
 * <p>Every test uses route ids of its own: bulkheads and circuit breakers are kept per route id for the whole
 * context, so tests cannot affect each other.
 */
class GatewayBulkheadIT extends GatewayIntegrationTestSupport {

    private static final int LIMIT = 3;
    private static final AtomicInteger ROUTE_SEQUENCE = new AtomicInteger();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @DynamicPropertySource
    static void smallConcurrencyLimit(DynamicPropertyRegistry registry) {
        registry.add("resilience4j.bulkhead.configs.default.max-concurrent-calls", () -> String.valueOf(LIMIT));
    }

    @Autowired
    private ReactiveResilience4jBulkheadProvider bulkheads;

    @Autowired
    private ReactiveResilience4JCircuitBreakerFactory circuitBreakers;

    private String routeA;
    private String routeB;
    private String routeC;
    private String routeDown;

    @BeforeEach
    void routes() {
        int n = ROUTE_SEQUENCE.incrementAndGet();
        routeA = "bh-a" + n;
        routeB = "bh-b" + n;
        routeC = "bh-c" + n;
        routeDown = "bh-down" + n;
        givenRoutes(holdRoute(routeA), holdRoute(routeB), holdRoute(routeC),
                route(routeDown, "/api/" + routeDown, "http://127.0.0.1:" + CLOSED_PORT));
        // Policies left by other test classes (shared database) must not rate-limit these requests.
        deleteAllPolicies();
        rateLimitsChanged(null, null);
        deleteRateLimitBuckets();
        STUB.reset();
    }

    @AfterEach
    void releaseBackend() {
        STUB.releaseHeld();
    }

    private static RouteRow holdRoute(String routeId) {
        return route(routeId, "/api/" + routeId, STUB.baseUrl()).strip(2).responseTimeout(15_000);
    }

    @Test
    void requestsOverTheLimitGet503ProblemDetailsWhileRequestsWithinItSucceed() throws Exception {
        assertThat(bulkhead(routeA).getBulkheadConfig().getMaxConcurrentCalls()).isEqualTo(LIMIT);
        // Within the limit: sequential requests never exceed it.
        for (int i = 0; i < 10; i++) {
            assertThat(get("/api/" + routeA + "/echo", UUID.randomUUID()).statusCode()).isEqualTo(200);
        }

        STUB.startHolding();
        List<CompletableFuture<HttpResponse<String>>> held = holdRequests(routeA, LIMIT);
        awaitHeld(LIMIT);

        List<UUID> rejectedIds = new ArrayList<>();
        List<CompletableFuture<HttpResponse<String>>> over = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            UUID requestId = UUID.randomUUID();
            rejectedIds.add(requestId);
            over.add(HTTP.sendAsync(request("/api/" + routeA + "/hold", requestId), HttpResponse.BodyHandlers.ofString()));
        }
        for (int i = 0; i < over.size(); i++) {
            HttpResponse<String> response = over.get(i).get();
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                    type -> assertThat(type).startsWith("application/problem+json"));
            JsonNode problem = json.readTree(response.body());
            assertThat(problem.get("status").asInt()).isEqualTo(503);
            assertThat(problem.get("code").asString()).isEqualTo("UPSTREAM_CONCURRENCY_LIMIT");
            assertThat(problem.get("detail").asString())
                    .isEqualTo("Too many concurrent requests to this service. Try again shortly.");
            assertThat(problem.get("requestId").asString()).isEqualTo(rejectedIds.get(i).toString());
            assertThat(response.headers().firstValue("X-Request-Id")).hasValue(rejectedIds.get(i).toString());
            assertThat(response.body()).doesNotContain(routeA).doesNotContainIgnoringCase("bulkhead")
                    .doesNotContain("resilience4j");
        }
        // Rejected requests never reached the backend.
        assertThat(STUB.hits("hold")).isEqualTo(LIMIT);

        STUB.releaseHeld();
        for (CompletableFuture<HttpResponse<String>> response : held) {
            assertThat(response.get().statusCode()).isEqualTo(200);
        }

        // 10 rejections (more than the window of 4 calls) are neither failures nor successes of the circuit.
        CircuitBreaker breaker = breaker(routeA);
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isZero();
        assertThat(breaker.getMetrics().getNumberOfNotPermittedCalls()).isZero();
        assertThat(breaker.getMetrics().getNumberOfSuccessfulCalls()).isEqualTo(4); // window of 4: all successes
        assertThat(bulkhead(routeA).getMetrics().getAvailableConcurrentCalls()).isEqualTo(LIMIT);
        assertThat(get("/api/" + routeA + "/echo", UUID.randomUUID()).statusCode()).isEqualTo(200);

        // Each rejection is stored once with its own outcome, client, service and route.
        UUID serviceId = serviceId(routeA);
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100))
                .until(() -> rejectedIds.stream().allMatch(id -> !rows(id).isEmpty()));
        for (UUID requestId : rejectedIds) {
            List<Map<String, Object>> rows = rows(requestId);
            assertThat(rows).hasSize(1);
            Map<String, Object> row = rows.getFirst();
            assertThat(((Number) row.get("status_code")).intValue()).isEqualTo(503);
            assertThat(row.get("outcome")).isEqualTo("CONCURRENCY_LIMITED");
            assertThat(row.get("client_id")).isEqualTo(ROUTING_CLIENT_ID);
            assertThat(row.get("service_id")).isEqualTo(serviceId);
            assertThat(row.get("route_id")).isEqualTo(routeA);
        }
    }

    @Test
    void theLimitAppliesPerRouteUnderConcurrentLoad() throws Exception {
        STUB.startHolding();
        List<CompletableFuture<HttpResponse<String>>> heldA = holdRequests(routeA, LIMIT);
        List<CompletableFuture<HttpResponse<String>>> heldB = holdRequests(routeB, LIMIT);
        awaitHeld(2 * LIMIT);

        // Both full routes refuse more; a third route on the same backend is unaffected.
        List<CompletableFuture<HttpResponse<String>>> mixed = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            mixed.add(HTTP.sendAsync(request("/api/" + (i % 2 == 0 ? routeA : routeB) + "/hold", UUID.randomUUID()),
                    HttpResponse.BodyHandlers.ofString()));
        }
        for (CompletableFuture<HttpResponse<String>> response : mixed) {
            assertThat(response.get().statusCode()).isEqualTo(503);
        }
        for (int i = 0; i < 5; i++) {
            assertThat(get("/api/" + routeC + "/echo", UUID.randomUUID()).statusCode()).isEqualTo(200);
        }
        assertThat(bulkhead(routeC).getMetrics().getAvailableConcurrentCalls()).isEqualTo(LIMIT);

        STUB.releaseHeld();
        for (CompletableFuture<HttpResponse<String>> response : concat(heldA, heldB)) {
            assertThat(response.get().statusCode()).isEqualTo(200);
        }
        for (String route : List.of(routeA, routeB)) {
            assertThat(breaker(route).getState()).isEqualTo(CircuitBreaker.State.CLOSED);
            assertThat(breaker(route).getMetrics().getNumberOfFailedCalls()).isZero();
            assertThat(bulkhead(route).getMetrics().getAvailableConcurrentCalls()).isEqualTo(LIMIT);
        }
    }

    @Test
    void permitsAreReleasedWhenClientsCancel() throws Exception {
        STUB.startHolding();
        List<Disposable> cancelled = new ArrayList<>();
        for (int i = 0; i < LIMIT; i++) {
            cancelled.add(WebClient.create(gatewayUrl()).get().uri("/api/" + routeA + "/hold")
                    .header("X-API-Key", ROUTING_KEY.value()).retrieve().toBodilessEntity().subscribe(
                            response -> { }, error -> { }));
        }
        awaitHeld(LIMIT);
        assertThat(bulkhead(routeA).getMetrics().getAvailableConcurrentCalls()).isZero();

        cancelled.forEach(Disposable::dispose);
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(50))
                .until(() -> bulkhead(routeA).getMetrics().getAvailableConcurrentCalls() == LIMIT);

        // The released permits are usable again: exactly LIMIT new calls pass while the backend still holds.
        List<CompletableFuture<HttpResponse<String>>> again = holdRequests(routeA, LIMIT);
        awaitHeld(2 * LIMIT);
        assertThat(get("/api/" + routeA + "/hold", UUID.randomUUID()).statusCode()).isEqualTo(503);
        STUB.releaseHeld();
        for (CompletableFuture<HttpResponse<String>> response : again) {
            assertThat(response.get().statusCode()).isEqualTo(200);
        }
        assertThat(breaker(routeA).getMetrics().getNumberOfFailedCalls()).isZero();
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(50))
                .until(() -> bulkhead(routeA).getMetrics().getAvailableConcurrentCalls() == LIMIT);
    }

    @Test
    void genuineBackendFailuresStillOpenTheCircuit() {
        for (int i = 0; i < 4; i++) {
            HttpResponse<String> response = get("/api/" + routeDown + "/x", UUID.randomUUID());
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("UPSTREAM_UNAVAILABLE");
        }
        CircuitBreaker breaker = breaker(routeDown);
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isEqualTo(4);
        // The open circuit answers without calling the backend, still as UPSTREAM_UNAVAILABLE (not a concurrency 503).
        HttpResponse<String> open = get("/api/" + routeDown + "/x", UUID.randomUUID());
        assertThat(open.statusCode()).isEqualTo(503);
        assertThat(json.readTree(open.body()).get("code").asString()).isEqualTo("UPSTREAM_UNAVAILABLE");
        assertThat(breaker.getMetrics().getNumberOfNotPermittedCalls()).isEqualTo(1);
        assertThat(bulkhead(routeDown).getMetrics().getAvailableConcurrentCalls()).isEqualTo(LIMIT);
    }

    // ----- helpers -----

    private List<CompletableFuture<HttpResponse<String>>> holdRequests(String routeId, int count) {
        List<CompletableFuture<HttpResponse<String>>> responses = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            responses.add(HTTP.sendAsync(request("/api/" + routeId + "/hold", UUID.randomUUID()),
                    HttpResponse.BodyHandlers.ofString()));
        }
        return responses;
    }

    private static void awaitHeld(int count) {
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(20)).until(() -> STUB.held() == count);
    }

    private HttpRequest request(String path, UUID requestId) {
        return HttpRequest.newBuilder(URI.create(gatewayUrl() + path))
                .timeout(Duration.ofSeconds(20))
                .header("X-Request-Id", requestId.toString())
                .header("X-API-Key", ROUTING_KEY.value())
                .GET()
                .build();
    }

    private HttpResponse<String> get(String path, UUID requestId) {
        try {
            return HTTP.send(request(path, requestId), HttpResponse.BodyHandlers.ofString());
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Bulkhead bulkhead(String routeId) {
        return bulkheads.getBulkheadRegistry().bulkhead(routeId);
    }

    private CircuitBreaker breaker(String routeId) {
        return circuitBreakers.getCircuitBreakerRegistry().circuitBreaker(routeId);
    }

    private static <T> List<T> concat(List<T> first, List<T> second) {
        List<T> all = new ArrayList<>(first);
        all.addAll(second);
        return all;
    }

    private static List<Map<String, Object>> rows(UUID requestId) {
        String sql = "SELECT status_code, outcome, client_id, service_id, route_id FROM request_logs WHERE request_id = ?";
        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, requestId);
            List<Map<String, Object>> rows = new ArrayList<>();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    rows.add(Map.of("status_code", result.getObject("status_code"),
                            "outcome", result.getString("outcome"),
                            "client_id", result.getObject("client_id"),
                            "service_id", result.getObject("service_id"),
                            "route_id", result.getString("route_id")));
                }
            }
            return rows;
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
