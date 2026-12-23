package com.richasingh.apigateway.gateway.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.common.apikey.ApiKeyGenerator;
import com.richasingh.apigateway.gateway.routing.GatewayIntegrationTestSupport;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.web.reactive.function.client.WebClient;
import org.testcontainers.containers.GenericContainer;
import reactor.core.publisher.Mono;

/**
 * Phase 9 over real HTTP: every request outcome is stored in {@code request_logs} of a real PostgreSQL 18.7 exactly
 * once, with the right fields and without sensitive data; health checks are not stored; concurrent requests; a
 * PostgreSQL outage is bridged by the buffer and the records arrive once it is back.
 *
 * <p>The test context is shared with other tests that also produce records, so every request here carries its own
 * {@code X-Request-Id} and rows are looked up by it.
 */
@ExtendWith(OutputCaptureExtension.class)
class GatewayRequestLogIT extends GatewayIntegrationTestSupport {

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Autowired
    private RequestLogBuffer buffer;

    @Autowired
    private RequestLogWriter writer;

    private UUID clientId;
    private IssuedKey key;

    @BeforeEach
    void routesAndClient() {
        DNS.answer("meta-log.test", List.of("169.254.169.254"));
        givenRoutes(route("logged", "/api/logged", STUB.baseUrl()).strip(2),
                route("nogrant", "/api/nogrant", STUB.baseUrl()).strip(2),
                route("slowlog", "/api/slowlog", STUB.baseUrl()).strip(2).responseTimeout(300),
                route("downlog", "/api/downlog", "http://127.0.0.1:" + CLOSED_PORT),
                route("metalog", "/api/metalog", "http://meta-log.test:" + STUB.port()),
                route("strictlog", "/api/strictlog", STUB.baseUrl()).strip(2).failClosed(),
                route("logged2", "/api/logged2", STUB.baseUrl()).strip(2),
                route("logged3", "/api/logged3", STUB.baseUrl()).strip(2));
        deleteAllPolicies();
        rateLimitsChanged(null, null);
        deleteRateLimitBuckets();
        redis.delete("apigw:auth-fail:127.0.0.1").block(Duration.ofSeconds(5));
        clientId = insertClient("logs");
        key = issueKey(clientId);
        for (String route : List.of("logged", "slowlog", "downlog", "metalog", "strictlog", "logged2", "logged3")) {
            grant(clientId, route);
        }
        STUB.reset();
    }

    // ----- Every outcome -----

    @Test
    void everyOutcomeIsStoredOnceWithItsStatusAndIds() {
        Map<UUID, Expected> expected = new HashMap<>();
        UUID loggedService = serviceId("logged");

        expected.put(send("GET", "/api/logged/echo/a?debug=1", key.value()),
                new Expected(200, "SUCCESS", clientId, loggedService, "logged"));
        expected.put(send("GET", "/api/logged/status/418", key.value()),
                new Expected(418, "UPSTREAM_CLIENT_ERROR", clientId, loggedService, "logged"));
        expected.put(send("GET", "/api/logged/status/500", key.value()),
                new Expected(500, "UPSTREAM_ERROR", clientId, loggedService, "logged"));
        expected.put(send("GET", "/api/logged/echo", null),
                new Expected(401, "AUTH_MISSING", null, null, null));
        expected.put(send("GET", "/api/logged/echo", new ApiKeyGenerator().generate().value()),
                new Expected(401, "AUTH_INVALID", null, null, null));
        expected.put(send("GET", "/api/nogrant/echo", key.value()),
                new Expected(403, "FORBIDDEN_SERVICE", clientId, serviceId("nogrant"), "nogrant"));
        expected.put(send("GET", "/api/no-such-route/x", key.value()),
                new Expected(404, "ROUTE_NOT_FOUND", clientId, null, null));
        expected.put(send("GET", "/api/logged/%2e%2e/echo", key.value()),
                new Expected(400, "REQUEST_REJECTED", null, null, null));
        expected.put(send("GET", "/api/slowlog/slow", key.value()),
                new Expected(504, "UPSTREAM_TIMEOUT", clientId, serviceId("slowlog"), "slowlog"));
        expected.put(send("GET", "/api/downlog/x", key.value()),
                new Expected(503, "UPSTREAM_UNAVAILABLE", clientId, serviceId("downlog"), "downlog"));
        expected.put(send("GET", "/api/metalog/latest", key.value()),
                new Expected(502, "SSRF_BLOCKED", clientId, serviceId("metalog"), "metalog"));

        UUID suspendedClient = insertClient("logs-suspended");
        IssuedKey suspendedKey = issueKey(suspendedClient);
        setClientStatus(suspendedClient, "SUSPENDED");
        expected.put(send("GET", "/api/logged/echo", suspendedKey.value()),
                new Expected(403, "CLIENT_SUSPENDED", null, null, null));

        insertPolicy(clientId, loggedService, 1, 1, 3_600);
        rateLimitsChanged(clientId, loggedService);
        expected.put(send("GET", "/api/logged/echo/first", key.value()),
                new Expected(200, "SUCCESS", clientId, loggedService, "logged"));
        expected.put(send("GET", "/api/logged/echo/second", key.value()),
                new Expected(429, "RATE_LIMITED", clientId, loggedService, "logged"));

        // Too many failed attempts from this address: an uncached key is refused before any lookup.
        redis.opsForValue().set("apigw:auth-fail:127.0.0.1", "100000", Duration.ofSeconds(60))
                .block(Duration.ofSeconds(5));
        expected.put(send("GET", "/api/logged/echo", new ApiKeyGenerator().generate().value()),
                new Expected(429, "AUTH_THROTTLED", null, null, null));
        redis.delete("apigw:auth-fail:127.0.0.1").block(Duration.ofSeconds(5));

        Map<UUID, List<LogRow>> rows = awaitRows(expected.keySet());
        expected.forEach((requestId, want) -> {
            assertThat(rows.get(requestId)).as("rows for %s", want.outcome()).hasSize(1);
            LogRow row = rows.get(requestId).getFirst();
            assertThat(row.statusCode()).as(want.outcome()).isEqualTo(want.status());
            assertThat(row.outcome()).isEqualTo(want.outcome());
            assertThat(row.clientId()).as("client of %s", want.outcome()).isEqualTo(want.clientId());
            assertThat(row.serviceId()).as("service of %s", want.outcome()).isEqualTo(want.serviceId());
            assertThat(row.routeId()).as("route of %s", want.outcome()).isEqualTo(want.routeId());
            assertThat(Uuid7.isUuid7(row.logId())).isTrue();
            assertThat(row.gatewayInstance()).isEqualTo("it-gateway");
            assertThat(row.clientIp()).isEqualTo("127.0.0.1");
            assertThat(row.method()).isEqualTo("GET");
            assertThat(row.latencyMs()).isNotNegative();
            // The API-key id is stored only together with an authenticated client.
            assertThat(row.apiKeyId()).isEqualTo(want.clientId() == null ? null : key.id());
        });
        assertThat(rows.values().stream().flatMap(List::stream).map(LogRow::path))
                .noneMatch(path -> path.contains("?") || path.contains("debug"));
        LogRow timeout = rows.entrySet().stream().filter(e -> expected.get(e.getKey()).status() == 504)
                .findFirst().orElseThrow().getValue().getFirst();
        assertThat(timeout.latencyMs()).isBetween(250, 5_000);
    }

    @Test
    void aClientAbortIsStoredAs499(CapturedOutput output) {
        UUID requestId = UUID.randomUUID();
        WebClient.create(gatewayUrl()).get().uri("/api/logged/slow").header("X-Request-Id", requestId.toString())
                .header("X-API-Key", key.value())
                .retrieve().toBodilessEntity()
                .timeout(Duration.ofMillis(300))
                .onErrorResume(ex -> Mono.empty())
                .block(Duration.ofSeconds(5));

        LogRow row = awaitRows(List.of(requestId)).get(requestId).getFirst();
        assertThat(row.statusCode()).isEqualTo(499);
        assertThat(row.outcome()).isEqualTo("CLIENT_ABORTED");
        assertThat(row.clientId()).isEqualTo(clientId);
        assertThat(row.routeId()).isEqualTo("logged");
        assertThat(awaitRows(List.of(requestId)).get(requestId)).hasSize(1);
    }

    @Test
    void aFailClosedRateLimitOutageAndAFailOpenDegradedRequestAreStored() {
        insertPolicy(clientId, serviceId("strictlog"), 100, 1, 60);
        insertPolicy(clientId, serviceId("logged"), 100, 1, 60);
        rateLimitsChanged(clientId, null);
        UUID closed;
        UUID open;
        pause(REDIS);
        try {
            closed = send("GET", "/api/strictlog/echo", key.value());
            open = send("GET", "/api/logged/echo", key.value());
        } finally {
            unpause(REDIS);
        }
        // Wait until rate limiting works again, so later tests start with a closed circuit.
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(300)).until(() ->
                get("/api/logged/echo/recovered", key.value(), UUID.randomUUID()).headers()
                        .firstValue("X-RateLimit-Limit").isPresent());

        Map<UUID, List<LogRow>> rows = awaitRows(List.of(closed, open));
        assertThat(rows.get(closed)).singleElement().satisfies(row -> {
            assertThat(row.statusCode()).isEqualTo(503);
            assertThat(row.outcome()).isEqualTo("RATE_LIMIT_UNAVAILABLE");
        });
        assertThat(rows.get(open)).singleElement().satisfies(row -> {
            assertThat(row.statusCode()).isEqualTo(200);
            assertThat(row.outcome()).isEqualTo("SUCCESS");
            assertThat(row.rateLimitDegraded()).isTrue();
        });
    }

    // ----- What is not stored -----

    @Test
    void credentialsHeadersQueryStringsAndBodiesAreNeverStored() throws Exception {
        UUID requestId = UUID.randomUUID();
        HttpRequest request = HttpRequest.newBuilder(URI.create(gatewayUrl()
                        + "/api/logged/echo/x?token=query-secret-123&password=hunter2"))
                .header("X-Request-Id", requestId.toString())
                .header("X-API-Key", key.value())
                .header("Authorization", "Bearer header-secret-jwt")
                .header("Cookie", "session=cookie-secret")
                .POST(HttpRequest.BodyPublishers.ofString("{\"password\":\"body-secret\"}"))
                .build();
        assertThat(HTTP.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
        // A rejected key is not stored either.
        String wrongKey = new ApiKeyGenerator().generate().value();
        UUID rejectedId = send("GET", "/api/logged/echo", wrongKey);

        awaitRows(List.of(requestId, rejectedId));
        String everything = query("SELECT row_to_json(r)::text AS j FROM request_logs r WHERE request_id IN (?, ?)",
                requestId, rejectedId).stream().map(r -> (String) r.get("j")).reduce("", String::concat);
        assertThat(everything)
                .contains("/api/logged/echo/x")
                .doesNotContain(key.value(), key.hash(), wrongKey, "query-secret", "hunter2", "header-secret",
                        "cookie-secret", "body-secret", "Bearer", "token=");
    }

    @Test
    void healthChecksAreNotStoredButOtherActuatorRequestsAre() {
        // Since Phase 10 health is served on the management port only (its requests are never logged, see
        // GatewayManagementIT); a misdirected probe on the API port gets 404 and is still not stored.
        UUID health = UUID.randomUUID();
        assertThat(get("/actuator/health", null, health).statusCode()).isEqualTo(404);
        UUID notExposed = send("GET", "/actuator/env", null);
        UUID healthPost = send("POST", "/actuator/health", null);

        Map<UUID, List<LogRow>> rows = awaitRows(List.of(notExposed, healthPost));
        assertThat(rows.get(notExposed)).singleElement()
                .satisfies(row -> assertThat(row.outcome()).isEqualTo("ROUTE_NOT_FOUND"));
        assertThat(rows.get(healthPost)).hasSize(1);
        awaitIdle();
        assertThat(rowsFor(health)).isEmpty();
    }

    // ----- Concurrency and duplicates -----

    @Test
    void concurrentRequestsAreEachStoredExactlyOnceAndReusedRequestIdsAreKept() {
        // Spread over three routes: each route's circuit breaker has a bulkhead of 25 concurrent calls (Phase 6).
        List<String> routes = List.of("/api/logged/echo/c", "/api/logged2/echo/c", "/api/logged3/echo/c");
        List<UUID> requestIds = IntStream.range(0, 54).mapToObj(i -> UUID.randomUUID()).toList();
        UUID reused = UUID.randomUUID();
        List<CompletableFuture<HttpResponse<String>>> calls = new ArrayList<>();
        for (int i = 0; i < requestIds.size(); i++) {
            calls.add(HTTP.sendAsync(request("GET", routes.get(i % routes.size()), key.value(), requestIds.get(i)),
                    HttpResponse.BodyHandlers.ofString()));
        }
        // The same client-supplied X-Request-Id five times: five requests, five records.
        for (int i = 0; i < 5; i++) {
            calls.add(HTTP.sendAsync(request("GET", "/api/logged2/echo/r", key.value(), reused),
                    HttpResponse.BodyHandlers.ofString()));
        }
        assertThat(calls.stream().map(CompletableFuture::join).map(HttpResponse::statusCode)).containsOnly(200);

        Map<UUID, List<LogRow>> rows = awaitRows(requestIds);
        assertThat(rows.values()).allSatisfy(list -> assertThat(list).hasSize(1));
        await().atMost(Duration.ofSeconds(10)).until(() -> rowsFor(reused).size() == 5);
        awaitIdle();
        List<LogRow> reusedRows = rowsFor(reused);
        assertThat(reusedRows).hasSize(5);
        assertThat(reusedRows.stream().map(LogRow::logId).distinct()).hasSize(5);
    }

    // ----- Database outage -----

    @Test
    void recordsWaitInTheBufferDuringADatabaseOutageAndAreWrittenOnceWhenItIsBack() {
        UUID cachedWarmUp = send("GET", "/api/logged/echo/warm", key.value());
        IssuedKey uncached = issueKey(clientId);
        awaitRows(List.of(cachedWarmUp));
        long failuresBefore = writer.failedAttempts();

        List<UUID> duringOutage = new ArrayList<>();
        UUID gatewayError;
        pause(POSTGRES);
        try {
            // Request handling does not wait for the database: a cached key still works.
            for (int i = 0; i < 10; i++) {
                UUID requestId = UUID.randomUUID();
                HttpResponse<String> response = get("/api/logged/echo/outage", key.value(), requestId);
                assertThat(response.statusCode()).isEqualTo(200);
                duringOutage.add(requestId);
            }
            // An uncached key cannot be checked: 503 GATEWAY_ERROR, recorded like any other outcome.
            gatewayError = send("GET", "/api/logged/echo", uncached.value());
            await().atMost(Duration.ofSeconds(10)).until(() -> writer.failedAttempts() > failuresBefore);
            assertThat(writer.inFlight() + buffer.size()).isGreaterThanOrEqualTo(11);
        } finally {
            unpause(POSTGRES);
        }

        List<UUID> all = new ArrayList<>(duringOutage);
        all.add(gatewayError);
        Map<UUID, List<LogRow>> rows = awaitRows(all);
        awaitIdle();
        assertThat(duringOutage).allSatisfy(id -> assertThat(rowsFor(id)).hasSize(1));
        assertThat(rows.get(gatewayError)).singleElement().satisfies(row -> {
            assertThat(row.statusCode()).isEqualTo(503);
            assertThat(row.outcome()).isEqualTo("GATEWAY_ERROR");
        });
    }

    // ----- Helpers -----

    private record Expected(int status, String outcome, UUID clientId, UUID serviceId, String routeId) {
    }

    record LogRow(UUID logId, UUID requestId, UUID clientId, UUID apiKeyId, UUID serviceId, String routeId,
            String method, String path, int statusCode, String outcome, int latencyMs, boolean rateLimitDegraded,
            String clientIp, String gatewayInstance, Instant createdAt) {
    }

    private HttpRequest request(String method, String path, String apiKey, UUID requestId) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(gatewayUrl() + path))
                .timeout(Duration.ofSeconds(20))
                .header("X-Request-Id", requestId.toString())
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (apiKey != null) {
            builder.header("X-API-Key", apiKey);
        }
        return builder.build();
    }

    private HttpResponse<String> get(String path, String apiKey, UUID requestId) {
        try {
            return HTTP.send(request("GET", path, apiKey, requestId), HttpResponse.BodyHandlers.ofString());
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** Sends a request with a new request id and returns that id. */
    private UUID send(String method, String path, String apiKey) {
        UUID requestId = UUID.randomUUID();
        try {
            HTTP.send(request(method, path, apiKey, requestId), HttpResponse.BodyHandlers.discarding());
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        return requestId;
    }

    /** Waits until every request id has a row, then until the writer is idle, and returns all rows per id. */
    private Map<UUID, List<LogRow>> awaitRows(Collection<UUID> requestIds) {
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100))
                .until(() -> requestIds.stream().allMatch(id -> !rowsFor(id).isEmpty()));
        awaitIdle();
        Map<UUID, List<LogRow>> rows = new HashMap<>();
        requestIds.forEach(id -> rows.put(id, rowsFor(id)));
        return rows;
    }

    /** Nothing buffered and no batch in flight (a later record of the same request would have been written). */
    private void awaitIdle() {
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(50))
                .until(() -> buffer.size() == 0 && writer.inFlight() == 0);
    }

    private static List<LogRow> rowsFor(UUID requestId) {
        return query("SELECT log_id, request_id, client_id, api_key_id, service_id, route_id, method, path, "
                + "status_code, outcome, latency_ms, rate_limit_degraded, host(client_ip) AS ip, gateway_instance, "
                + "created_at FROM request_logs WHERE request_id = ?", requestId).stream()
                .map(r -> new LogRow((UUID) r.get("log_id"), (UUID) r.get("request_id"), (UUID) r.get("client_id"),
                        (UUID) r.get("api_key_id"), (UUID) r.get("service_id"), (String) r.get("route_id"),
                        (String) r.get("method"), (String) r.get("path"), ((Number) r.get("status_code")).intValue(),
                        (String) r.get("outcome"), ((Number) r.get("latency_ms")).intValue(),
                        (Boolean) r.get("rate_limit_degraded"), (String) r.get("ip"),
                        (String) r.get("gateway_instance"), ((java.sql.Timestamp) r.get("created_at")).toInstant()))
                .toList();
    }

    private static List<Map<String, Object>> query(String sql, Object... parameters) {
        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            try (ResultSet result = statement.executeQuery()) {
                int columns = result.getMetaData().getColumnCount();
                while (result.next()) {
                    Map<String, Object> row = new HashMap<>();
                    for (int c = 1; c <= columns; c++) {
                        row.put(result.getMetaData().getColumnLabel(c), result.getObject(c));
                    }
                    rows.add(row);
                }
            }
            return rows;
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void pause(GenericContainer<?> container) {
        container.getDockerClient().pauseContainerCmd(container.getContainerId()).exec();
    }

    private static void unpause(GenericContainer<?> container) {
        container.getDockerClient().unpauseContainerCmd(container.getContainerId()).exec();
    }
}
