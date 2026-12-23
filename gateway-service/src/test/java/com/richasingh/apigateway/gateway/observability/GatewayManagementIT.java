package com.richasingh.apigateway.gateway.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.common.apikey.ApiKeyGenerator;
import com.richasingh.apigateway.gateway.routing.GatewayIntegrationTestSupport;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.net.URI;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.JsonNode;

/**
 * Phase 10 over real HTTP: the management server's access rules, its isolation from API traffic, the exact values
 * and safety of the gateway metrics in the full Prometheus scrape, and the health probes during Redis and
 * PostgreSQL outages.
 */
@ExtendWith(OutputCaptureExtension.class)
class GatewayManagementIT extends GatewayIntegrationTestSupport {

    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final SecureRandom RANDOM = new SecureRandom();

    @Autowired
    private MeterRegistry registry;

    private String route;

    @BeforeEach
    void freshRoute() {
        route = "mgmt-" + SEQUENCE.incrementAndGet();
        givenRoutes(route(route, "/api/" + route, STUB.baseUrl()).strip(2));
        deleteAllPolicies();
        rateLimitsChanged(null, null);
        deleteRateLimitBuckets();
        STUB.reset();
    }

    // ----- Access control -----

    @Test
    void publicProbesShowTheStatusOnlyAndEverythingElseNeedsTheToken() {
        for (String probe : List.of("/actuator/health/liveness", "/actuator/health/readiness")) {
            JsonNode body = json.readTree(managementClient().get().uri(probe).exchange()
                    .expectStatus().isOk()
                    .expectBody(String.class).returnResult().getResponseBody());
            assertThat(body.get("status").asString()).isEqualTo("UP");
            // Status only: no component names, details, versions or groups.
            assertThat(body.propertyNames()).containsExactly("status");
        }
        // The overall health lists the group names, so it needs the token like every component.
        for (String path : List.of("/actuator/health", "/actuator/prometheus", "/actuator/health/redis",
                "/actuator/health/r2dbc",
                "/actuator/health/gatewayConfig", "/actuator/info", "/actuator", "/actuator/env",
                "/actuator/heapdump")) {
            managementClient().get().uri(path).exchange()
                    .expectStatus().isUnauthorized()
                    .expectHeader().valueEquals(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"management\"")
                    .expectBody().isEmpty();
        }
    }

    @Test
    void wrongTokensOtherSchemesAndApiCredentialsAreRefused() {
        String otherToken = Base64.getEncoder().encodeToString(randomBytes(32));
        List<String> refused = List.of("Bearer " + otherToken, "Bearer ", "Bearer " + TEST_MANAGEMENT_TOKEN + "x",
                "Bearer " + TEST_MANAGEMENT_TOKEN.substring(1), "Basic " + TEST_MANAGEMENT_TOKEN,
                TEST_MANAGEMENT_TOKEN, "Bearer " + ROUTING_KEY.value());
        for (String authorization : refused) {
            managementClient().get().uri("/actuator/prometheus").header(HttpHeaders.AUTHORIZATION, authorization)
                    .exchange().expectStatus().isUnauthorized();
            // A wrong token never falls back to the anonymous status view either.
            managementClient().get().uri("/actuator/health/readiness")
                    .header(HttpHeaders.AUTHORIZATION, authorization).exchange().expectStatus().isUnauthorized();
        }
        // An API key is not a management credential.
        managementClient().get().uri("/actuator/prometheus").header("X-API-Key", ROUTING_KEY.value())
                .exchange().expectStatus().isUnauthorized();
        // The scheme name is case-insensitive.
        managementClient().get().uri("/actuator/prometheus")
                .header(HttpHeaders.AUTHORIZATION, "bearer " + TEST_MANAGEMENT_TOKEN)
                .exchange().expectStatus().isOk();
    }

    @Test
    void theTokenUnlocksMetricsAndDetailedHealthButNoOtherEndpoint() {
        authorizedManagementClient().get().uri("/actuator/prometheus").exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_PLAIN);

        JsonNode health = json.readTree(authorizedManagementClient().get().uri("/actuator/health").exchange()
                .expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody());
        assertThat(health.get("components").propertyNames())
                .contains("gatewayConfig", "r2dbc", "redis", "livenessState", "readinessState", "ping");
        assertThat(health.at("/components/gatewayConfig/details/routesLoaded").asBoolean()).isTrue();

        JsonNode readiness = json.readTree(authorizedManagementClient().get().uri("/actuator/health/readiness")
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody());
        assertThat(readiness.get("components").propertyNames())
                .containsExactlyInAnyOrder("readinessState", "gatewayConfig");
        JsonNode liveness = json.readTree(authorizedManagementClient().get().uri("/actuator/health/liveness")
                .exchange().expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody());
        assertThat(liveness.get("components").propertyNames()).containsExactly("livenessState");

        for (String path : List.of("/actuator/env", "/actuator/heapdump", "/actuator/beans", "/actuator/configprops",
                "/actuator/loggers", "/actuator/threaddump", "/actuator/mappings", "/actuator/gateway/routes")) {
            authorizedManagementClient().get().uri(path).exchange().expectStatus().isNotFound();
        }
        // Read-only: other methods are refused even with the token.
        authorizedManagementClient().post().uri("/actuator/prometheus").exchange().expectStatus().isNotFound();
        authorizedManagementClient().delete().uri("/actuator/health").exchange().expectStatus().isNotFound();
    }

    @Test
    void apiRoutesCannotBeReachedThroughTheManagementPort() {
        String path = "/api/" + route + "/echo";
        client().get().uri(path).exchange().expectStatus().isOk();
        STUB.reset();

        WebTestClient withApiKey = managementClient().mutate().defaultHeader("X-API-Key", ROUTING_KEY.value())
                .build();
        WebTestClient withBoth = authorizedManagementClient().mutate()
                .defaultHeader("X-API-Key", ROUTING_KEY.value()).build();
        for (WebTestClient management : List.of(managementClient(), withApiKey, withBoth)) {
            management.get().uri(path).exchange().expectStatus().isNotFound();
            management.post().uri(path).bodyValue("x").exchange().expectStatus().isNotFound();
            management.get().uri("/").exchange().expectStatus().isNotFound();
        }
        assertThat(STUB.totalHits()).isZero();
    }

    // ----- Management traffic is not API traffic -----

    @Test
    void scrapesAndProbesCreateNoRequestLogRecordOrRequestMetric(CapturedOutput output) {
        client().get().uri("/api/" + route + "/echo").exchange().expectStatus().isOk();
        await().atMost(Duration.ofSeconds(10)).until(() -> requestCount() > 0);
        double requestsBefore = requestCount();
        // Records of earlier tests in this shared context may still be in flight: start from a settled count.
        long[] settled = {-1};
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(500)).until(() -> {
            long now = countRows("SELECT count(*) FROM request_logs");
            boolean stable = now == settled[0];
            settled[0] = now;
            return stable;
        });
        long rowsBefore = settled[0];
        long actuatorRowsBefore = countRows("SELECT count(*) FROM request_logs WHERE path LIKE '/actuator%'");
        int linesBefore = requestLines(output);

        for (int i = 0; i < 5; i++) {
            String requestId = UUID.randomUUID().toString();
            authorizedManagementClient().get().uri("/actuator/prometheus").header("X-Request-Id", requestId)
                    .exchange().expectStatus().isOk()
                    .expectHeader().doesNotExist("X-Request-Id");
            managementClient().get().uri("/actuator/health/readiness").exchange().expectStatus().isOk();
            managementClient().get().uri("/actuator/health/liveness").exchange().expectStatus().isOk();
            managementClient().get().uri("/actuator/prometheus").exchange().expectStatus().isUnauthorized();
            managementClient().get().uri("/api/" + route + "/echo").exchange().expectStatus().isNotFound();
        }

        // Give a record that should not exist the time to be written (flush interval 100 ms).
        await().pollDelay(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(2)).until(() -> true);
        assertThat(requestCount()).isEqualTo(requestsBefore);
        assertThat(countRows("SELECT count(*) FROM request_logs")).isEqualTo(rowsBefore);
        // (Other test classes share this database and store API-port /actuator requests, so compare.)
        assertThat(countRows("SELECT count(*) FROM request_logs WHERE path LIKE '/actuator%'"))
                .isEqualTo(actuatorRowsBefore);
        assertThat(requestLines(output)).isEqualTo(linesBefore);
        assertThat(output.getAll()).doesNotContain("path=\"/actuator/prometheus\"", TEST_MANAGEMENT_TOKEN);
    }

    // ----- Metric values -----

    @Test
    void requestMetricsCountEveryOutcomeExactlyPerRoute() {
        String echo = "/api/" + route + "/echo";
        double unknownBefore = requestCount("none", "GET", "ROUTE_NOT_FOUND", "4xx");
        double anonymousBefore = requestCount("none", "GET", "AUTH_MISSING", "4xx");

        for (int i = 0; i < 3; i++) {
            client().get().uri(echo).exchange().expectStatus().isOk();
        }
        client().post().uri(echo).bodyValue("x").exchange().expectStatus().isOk();
        client().get().uri("/api/" + route + "/status/503").exchange().expectStatus().isEqualTo(503);
        client().get().uri("/api/" + route + "/status/404").exchange().expectStatus().isNotFound();
        client().get().uri("/no-such-route-" + route).exchange().expectStatus().isNotFound();
        anonymousClient().get().uri(echo).exchange().expectStatus().isUnauthorized();

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(requestCount(route, "GET", "SUCCESS", "2xx")).isEqualTo(3);
            assertThat(requestCount(route, "POST", "SUCCESS", "2xx")).isEqualTo(1);
            assertThat(requestCount(route, "GET", "UPSTREAM_ERROR", "5xx")).isEqualTo(1);
            assertThat(requestCount(route, "GET", "UPSTREAM_CLIENT_ERROR", "4xx")).isEqualTo(1);
            assertThat(requestCount("none", "GET", "ROUTE_NOT_FOUND", "4xx")).isEqualTo(unknownBefore + 1);
            assertThat(requestCount("none", "GET", "AUTH_MISSING", "4xx")).isEqualTo(anonymousBefore + 1);
            Timer duration = registry.find(GatewayMetrics.REQUEST_DURATION).tag("route", route).timer();
            assertThat(duration).isNotNull();
            assertThat(duration.count()).isEqualTo(6);
        });

        // The same values in the Prometheus scrape, with the 11 latency buckets (plus +Inf) of the route.
        List<PrometheusScrape.Sample> samples = PrometheusScrape.parse(scrape());
        assertThat(samples).anySatisfy(sample -> {
            assertThat(sample.name()).isEqualTo("gateway_requests_seconds_count");
            assertThat(sample.labels()).containsExactlyInAnyOrderEntriesOf(Map.of("application", "gateway-service",
                    "route", route, "method", "GET", "outcome", "SUCCESS", "status_class", "2xx"));
            assertThat(Double.parseDouble(sample.value())).isEqualTo(3);
        });
        List<PrometheusScrape.Sample> buckets = samples.stream()
                .filter(sample -> sample.name().equals("gateway_request_duration_seconds_bucket")
                        && route.equals(sample.labels().get("route")))
                .toList();
        assertThat(buckets).extracting(sample -> sample.labels().get("le")).containsExactlyInAnyOrder("0.005",
                "0.01", "0.025", "0.05", "0.1", "0.25", "0.5", "1.0", "2.5", "5.0", "10.0", "+Inf");
        assertThat(buckets).filteredOn(sample -> sample.labels().get("le").equals("+Inf")).singleElement()
                .satisfies(sample -> assertThat(Double.parseDouble(sample.value())).isEqualTo(6));
    }

    @Test
    void rateLimitDecisionsAreCountedByOutcomeAndScope() {
        UUID serviceId = serviceId(route);
        insertPolicy(ROUTING_CLIENT_ID, serviceId, 2, 1, 3600);
        rateLimitsChanged(ROUTING_CLIENT_ID, serviceId);
        double allowedBefore = decisions("ALLOWED", "CLIENT_SERVICE");
        double rejectedBefore = decisions("REJECTED", "CLIENT_SERVICE");

        String echo = "/api/" + route + "/echo";
        client().get().uri(echo).exchange().expectStatus().isOk();
        client().get().uri(echo).exchange().expectStatus().isOk();
        client().get().uri(echo).exchange().expectStatus().isEqualTo(429);

        assertThat(decisions("ALLOWED", "CLIENT_SERVICE")).isEqualTo(allowedBefore + 2);
        assertThat(decisions("REJECTED", "CLIENT_SERVICE")).isEqualTo(rejectedBefore + 1);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(requestCount(route, "GET", "RATE_LIMITED", "4xx")).isEqualTo(1));
        assertThat(scrape()).contains("gateway_ratelimit_decisions_total{application=\"gateway-service\","
                + "outcome=\"REJECTED\",scope=\"CLIENT_SERVICE\"}");
    }

    @Test
    void operationalMetricsAreExposed() {
        String scrape = scrape();
        // The rate-limit Redis breaker reports exactly one current state (which one depends on earlier tests in
        // this shared context that paused Redis).
        List<PrometheusScrape.Sample> breaker = PrometheusScrape.parse(scrape).stream()
                .filter(sample -> sample.name().equals("resilience4j_circuitbreaker_state")
                        && "rate-limit-redis".equals(sample.labels().get("name")))
                .toList();
        assertThat(breaker).extracting(sample -> sample.labels().get("state"))
                .contains("closed", "open", "half_open");
        assertThat(breaker).filteredOn(sample -> Double.parseDouble(sample.value()) == 1).hasSize(1);
        assertThat(scrape)
                // Phase 9 request-log meters, now scraped.
                .contains("gateway_request_logs_accepted_total{", "gateway_request_logs_dropped_total{",
                        "gateway_request_logs_written_total{", "gateway_request_logs_buffered{")
                // Routes, policies, Redis rate-limit calls and circuit breaker, auth, configuration events.
                .contains("gateway_routes_active{", "gateway_routes_reloads_total{application=\"gateway-service\","
                        + "result=\"success\"}", "gateway_routes_last_success_seconds{")
                .contains("gateway_ratelimit_policies_loads_total{", "gateway_ratelimit_policies_last_success_seconds{")
                .contains("gateway_ratelimit_redis_calls_total{application=\"gateway-service\",result=\"success\"}")
                .contains("gateway_auth_credential_lookups_total{", "gateway_auth_credential_loads_total{",
                        "gateway_auth_throttle_unavailable_total{")
                .contains("gateway_config_events_total{application=\"gateway-service\",result=\"applied\","
                        + "type=\"ROUTES_CHANGED\"}", "gateway_config_resyncs_total{",
                        "gateway_config_subscription_active{application=\"gateway-service\"} 1")
                // Standard JVM and connection-pool meters.
                .contains("jvm_memory_used_bytes{", "process_cpu_usage{", "r2dbc_pool_acquired_connections{");
    }

    // ----- Label safety -----

    @Test
    void theCompleteScrapeContainsOnlyBoundedLabelsAndNoSensitiveValue() {
        // Traffic that carries every kind of sensitive value the gateway sees.
        String secretPath = "/api/" + route + "/echo/scrape-secret-path";
        client().get().uri(secretPath + "?token=scrape-secret-query").header("X-Forwarded-For", "203.0.113.77")
                .header("Authorization", "Bearer scrape-secret-bearer").exchange().expectStatus().isOk();
        String unknownKey = new ApiKeyGenerator().generate().value();
        clientWithKey(unknownKey).get().uri(secretPath).exchange().expectStatus().isUnauthorized();
        client().get().uri("/scrape-secret-unknown-route").exchange().expectStatus().isNotFound();
        await().atMost(Duration.ofSeconds(10)).until(() -> requestCount(route, "GET", "SUCCESS", "2xx") == 1);

        String scrape = scrape();
        List<PrometheusScrape.Sample> samples = PrometheusScrape.parse(scrape);
        assertThat(samples).hasSizeGreaterThan(100);

        Set<String> labelKeys = samples.stream().flatMap(s -> s.labels().keySet().stream())
                .collect(Collectors.toCollection(TreeSet::new));
        assertThat(labelKeys).as("label names in the scrape").isSubsetOf(PrometheusScrape.ALLOWED_GATEWAY_LABELS);

        // Route labels are configured route ids (series of routes removed by earlier tests stay until a restart),
        // or the fixed none/invalid values; never a request path.
        Set<String> routeLabels = PrometheusScrape.values(samples, "route");
        assertThat(routeLabels).contains(route, GatewayMetrics.NO_ROUTE).allSatisfy(label -> assertThat(label)
                .matches(GatewayMetrics.NO_ROUTE + "|" + GatewayMetrics.INVALID_ROUTE + "|[a-z0-9][a-z0-9-]{0,63}"));
        assertThat(routeLabels).noneMatch(label -> label.contains("scrape-secret"));
        assertThat(PrometheusScrape.values(samples, s -> s.name().startsWith("resilience4j_"), "name"))
                .allSatisfy(name -> assertThat(name).matches("rate-limit-redis|[a-z0-9][a-z0-9-]{0,63}"));
        assertThat(PrometheusScrape.values(samples, "outcome")).isSubsetOf(PrometheusScrape.ALLOWED_OUTCOMES);
        assertThat(PrometheusScrape.values(samples, "status_class"))
                .isSubsetOf(Set.of("1xx", "2xx", "3xx", "4xx", "5xx", "other"));
        assertThat(PrometheusScrape.values(samples, "method"))
                .isSubsetOf(Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE", "OTHER"));
        assertThat(PrometheusScrape.values(samples, "db_system")).isSubsetOf(Set.of("redis", "postgresql"));
        // HTTP-server meters carry URI templates only: the API catch-all and the actuator endpoints' patterns.
        assertThat(PrometheusScrape.values(samples, "uri")).allSatisfy(uri -> assertThat(uri)
                .matches("UNKNOWN|NOT_FOUND|REDIRECTION|root|/\\*\\*|/actuator(/[a-z]+)*(/\\{\\*?[a-z]+\\})?"));

        URI stub = URI.create(STUB.baseUrl());
        List<String> sensitive = List.of(ROUTING_KEY.value(), ROUTING_KEY.hash(), unknownKey,
                ROUTING_CLIENT_ID.toString(), serviceId(route).toString(), STUB.baseUrl(), stub.getAuthority(),
                POSTGRES.getJdbcUrl(), POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432),
                REDIS.getHost() + ":" + REDIS.getMappedPort(6379), "127.0.0.1:" + REDIS.getMappedPort(6379),
                TEST_PEPPER, TEST_MANAGEMENT_TOKEN, "scrape-secret", "203.0.113.77", "X-API-Key");
        assertThat(scrape).doesNotContain(sensitive.toArray(String[]::new));
        // No sample carries a request path or a UUID (client, service, key or request ids) in any label.
        assertThat(samples).allSatisfy(sample -> assertThat(sample.labels().values()).noneMatch(value ->
                value.startsWith("/api/") || value.matches(".*[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-.*")));
    }

    // ----- Probes during outages -----

    @Test
    void redisOutageLeavesReadinessAndLivenessUpWhileDetailedHealthReportsIt() {
        pause(REDIS);
        try {
            assertProbesUp();
            JsonNode health = json.readTree(authorizedManagementClient().get().uri("/actuator/health")
                    .exchange().expectStatus().isEqualTo(503)
                    .expectBody(String.class).returnResult().getResponseBody());
            assertThat(health.at("/components/redis/status").asString()).isEqualTo("DOWN");
            assertThat(health.at("/components/gatewayConfig/status").asString()).isEqualTo("UP");
            // The public probes still show only the status.
            JsonNode anonymous = json.readTree(managementClient().get().uri("/actuator/health/readiness").exchange()
                    .expectStatus().isOk().expectBody(String.class).returnResult().getResponseBody());
            assertThat(anonymous.propertyNames()).containsExactly("status");
        } finally {
            unpause(REDIS);
        }
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                authorizedManagementClient().get().uri("/actuator/health").exchange().expectStatus().isOk());
    }

    @Test
    void postgresOutageAfterTheInitialLoadLeavesReadinessAndLivenessUp() {
        // Loads the key and its grant into the caches (TTL 5 s in tests) before the outage.
        client().get().uri("/api/" + route + "/echo").exchange().expectStatus().isOk();
        pause(POSTGRES);
        try {
            assertProbesUp();
            // Cached configuration keeps serving the routed traffic of an already-known key.
            client().get().uri("/api/" + route + "/echo").exchange().expectStatus().isOk();
            assertProbesUp();
        } finally {
            unpause(POSTGRES);
        }
    }

    // ----- Helpers -----

    private void assertProbesUp() {
        for (String probe : List.of("/actuator/health/readiness", "/actuator/health/liveness")) {
            long started = System.nanoTime();
            managementClient().get().uri(probe).exchange().expectStatus().isOk()
                    .expectBody().jsonPath("$.status").isEqualTo("UP");
            // The probes read in-memory state only: they never wait for a hanging dependency.
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
        }
    }

    private double requestCount(String routeLabel, String method, String outcome, String statusClass) {
        Timer timer = registry.find(GatewayMetrics.REQUESTS).tags("route", routeLabel, "method", method,
                "outcome", outcome, "status_class", statusClass).timer();
        return timer == null ? 0 : timer.count();
    }

    private double requestCount() {
        return registry.find(GatewayMetrics.REQUESTS).timers().stream().mapToDouble(Timer::count).sum();
    }

    private double decisions(String outcome, String scope) {
        Counter counter = registry.find(GatewayMetrics.RATE_LIMIT_DECISIONS).tags("outcome", outcome, "scope", scope)
                .counter();
        return counter == null ? 0 : counter.count();
    }

    private static int requestLines(CapturedOutput output) {
        return (int) output.getAll().lines().filter(line -> line.contains("gateway.requests")).count();
    }

    private static byte[] randomBytes(int count) {
        byte[] bytes = new byte[count];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static long countRows(String sql) {
        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet result = statement.executeQuery()) {
            result.next();
            return result.getLong(1);
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void pause(GenericContainer<?> container) {
        container.getDockerClient().pauseContainerCmd(container.getContainerId()).exec();
    }

    private static void unpause(GenericContainer<?> container) {
        container.getDockerClient().unpauseContainerCmd(container.getContainerId()).exec();
    }}
