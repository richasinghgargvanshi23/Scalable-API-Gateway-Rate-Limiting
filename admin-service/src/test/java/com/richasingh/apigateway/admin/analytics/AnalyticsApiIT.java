package com.richasingh.apigateway.admin.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.richasingh.apigateway.admin.adminuser.AdminRole;
import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.adminuser.AdminUserRepository;
import com.richasingh.apigateway.admin.auth.JwtTokenService;
import com.richasingh.apigateway.admin.support.AdminHttpClient;
import com.richasingh.apigateway.admin.support.PostgresContainerConfiguration;
import com.richasingh.apigateway.admin.support.RedisContainerConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration;
import com.richasingh.apigateway.admin.support.TestSecrets;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import javax.sql.DataSource;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.security.crypto.password.PasswordEncoder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The analytics API end to end: real HTTP, JWT and PostgreSQL 18.7. Each test seeds a known set of request logs in a
 * three-hour window of its own (a random hour 100 to 400 days ago), so the expected figures are exact and no other
 * test's rows fall into it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresContainerConfiguration.class, RedisContainerConfiguration.class, SecurityTestConfiguration.class})
class AnalyticsApiIT {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String BASE = "/api/v1/analytics";

    @LocalServerPort
    private int port;

    @Autowired private AdminUserRepository adminUsers;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JwtTokenService tokens;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JsonMapper json;
    @Autowired private DataSource dataSource;

    private AdminHttpClient http;
    private String admin;
    private String viewer;

    private Instant start;
    private Instant end;
    private String clientA;
    private String clientB;
    private UUID deletedClient;
    private String serviceS1;
    private String serviceS2;
    private String routeS1;

    @BeforeEach
    void seed() {
        http = new AdminHttpClient(port, json);
        admin = tokenFor(AdminRole.ADMIN);
        viewer = tokenFor(AdminRole.VIEWER);
        String suffix = suffix();
        clientA = create("/api/v1/clients", Map.of("name", "Client A " + suffix));
        clientB = create("/api/v1/clients", Map.of("name", "Client B " + suffix));
        routeS1 = "s1-" + suffix;
        serviceS1 = create("/api/v1/backend-services", Map.of("name", "Service S1 " + suffix, "routeId", routeS1,
                "pathPrefix", "/api/" + routeS1, "targetUri", "https://203.0.113.10"));
        serviceS2 = create("/api/v1/backend-services", Map.of("name", "Service S2 " + suffix, "routeId",
                "s2-" + suffix, "pathPrefix", "/api/s2-" + suffix, "targetUri", "https://203.0.113.10"));
        deletedClient = UUID.randomUUID();

        start = Instant.now().truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(24L * 100 + RANDOM.nextInt(24 * 300)));
        end = start.plus(Duration.ofHours(3));
        UUID a = UUID.fromString(clientA);
        UUID b = UUID.fromString(clientB);
        UUID s1 = UUID.fromString(serviceS1);
        UUID s2 = UUID.fromString(serviceS2);

        // Hour 0: client A on S1, 4 successes, 1 rate-limited; a since-deleted client, 1 success.
        int minute = 1;
        for (int latency : new int[] {10, 20, 30, 40}) {
            insert(minute++, a, s1, "GET", 200, "SUCCESS", latency, false);
        }
        insert(minute++, a, s1, "GET", 429, "RATE_LIMITED", 1, false);
        insert(minute, deletedClient, s1, "GET", 200, "SUCCESS", 7, false);
        // Hour 1: client A on S1, 2 upstream errors and 1 success during a Redis outage (fail-open).
        insert(61, a, s1, "POST", 502, "UPSTREAM_ERROR", 100, false);
        insert(62, a, s1, "POST", 502, "UPSTREAM_ERROR", 300, false);
        insert(63, a, s1, "POST", 201, "SUCCESS", 50, true);
        // Hour 2: client B on S2, 3 successes; 2 requests without an API key.
        insert(121, b, s2, "GET", 200, "SUCCESS", 5, false);
        insert(122, b, s2, "GET", 200, "SUCCESS", 5, false);
        insert(123, b, s2, "GET", 200, "SUCCESS", 5, false);
        insert(124, null, null, "GET", 401, "AUTH_MISSING", 2, false);
        insert(125, null, null, "GET", 401, "AUTH_MISSING", 2, false);
        // Just outside [start, end): must never be counted.
        insertAt(start.minusMillis(1), a, s1, "GET", 500, "GATEWAY_ERROR", 9999, false);
        insertAt(end, a, s1, "GET", 500, "GATEWAY_ERROR", 9999, false);
    }

    @Test
    void theOverviewAggregatesExactlyTheRowsOfTheRange() {
        JsonNode overview = ok(BASE + "/overview?" + range() + "&interval=HOUR", viewer);

        assertThat(overview.at("/window/from").asString()).isEqualTo(start.toString());
        assertThat(overview.at("/window/interval").asString()).isEqualTo("HOUR");
        JsonNode summary = overview.get("summary");
        assertThat(summary.get("totalRequests").asLong()).isEqualTo(14);
        assertThat(summary.get("successfulRequests").asLong()).isEqualTo(9);
        assertThat(summary.get("failedRequests").asLong()).isEqualTo(5);
        assertThat(summary.get("successRate").asDouble()).isEqualTo(0.6429);
        assertThat(summary.get("rateLimitedRequests").asLong()).isEqualTo(1);
        assertThat(summary.get("rateLimitDegradedRequests").asLong()).isEqualTo(1);
        assertThat(summary.at("/latency/averageMs").asDouble()).isEqualTo(41.21); // 577 / 14
        assertThat(summary.at("/latency/minMs").asInt()).isEqualTo(1);
        assertThat(summary.at("/latency/maxMs").asInt()).isEqualTo(300);

        assertThat(counts(overview.get("statusCodes"), "statusCode"))
                .isEqualTo(Map.of("200", 8L, "201", 1L, "401", 2L, "429", 1L, "502", 2L));
        assertThat(counts(overview.get("outcomes"), "outcome")).isEqualTo(
                Map.of("SUCCESS", 9L, "UPSTREAM_ERROR", 2L, "AUTH_MISSING", 2L, "RATE_LIMITED", 1L));

        JsonNode series = overview.get("timeSeries");
        assertThat(series).hasSize(3);
        assertThat(series.get(0).get("start").asString()).isEqualTo(start.toString());
        assertThat(series.get(0).get("totalRequests").asLong()).isEqualTo(6);
        assertThat(series.get(0).get("failedRequests").asLong()).isEqualTo(1);
        assertThat(series.get(1).get("totalRequests").asLong()).isEqualTo(3);
        assertThat(series.get(1).get("failedRequests").asLong()).isEqualTo(2);
        assertThat(series.get(1).get("averageLatencyMs").asDouble()).isEqualTo(150.0);
        assertThat(series.get(2).get("totalRequests").asLong()).isEqualTo(5);

        JsonNode clients = overview.get("topClients");
        assertThat(clients).hasSize(3);
        assertThat(clients.get(0).get("clientId").asString()).isEqualTo(clientA);
        assertThat(clients.get(0).get("clientName").asString()).startsWith("Client A");
        assertThat(clients.get(0).get("totalRequests").asLong()).isEqualTo(8);
        assertThat(clients.get(0).get("failedRequests").asLong()).isEqualTo(3);
        assertThat(clients.get(0).get("rateLimitedRequests").asLong()).isEqualTo(1);
        assertThat(clients.get(1).get("clientId").asString()).isEqualTo(clientB);
        assertThat(clients.get(2).get("clientId").asString()).isEqualTo(deletedClient.toString());
        assertThat(clients.get(2).get("clientName").isNull()).isTrue();

        JsonNode services = overview.get("topServices");
        assertThat(services).hasSize(2);
        assertThat(services.get(0).get("serviceId").asString()).isEqualTo(serviceS1);
        assertThat(services.get(0).get("routeId").asString()).isEqualTo(routeS1);
        assertThat(services.get(0).get("totalRequests").asLong()).isEqualTo(9);
        assertThat(services.get(1).get("serviceId").asString()).isEqualTo(serviceS2);
        assertThat(services.get(1).get("totalRequests").asLong()).isEqualTo(3);
    }

    @Test
    void emptyBucketsAreFilledWithZerosAndAnEmptyRangeHasNoLatency() {
        Instant emptyStart = start.minus(Duration.ofDays(2));
        JsonNode overview = ok(BASE + "/overview?from=" + emptyStart + "&to=" + emptyStart.plus(Duration.ofHours(2))
                + "&interval=MINUTE", admin);
        assertThat(overview.at("/summary/totalRequests").asLong()).isZero();
        assertThat(overview.at("/summary/successRate").asDouble()).isZero();
        assertThat(overview.at("/summary/latency/averageMs").isNull()).isTrue();
        assertThat(overview.get("timeSeries")).hasSize(120);
        assertThat(overview.get("topClients")).isEmpty();

        // Minute buckets over the seeded range: 180 buckets, 14 requests in total, most buckets empty.
        JsonNode minutes = ok(BASE + "/overview?" + range() + "&interval=MINUTE", admin).get("timeSeries");
        assertThat(minutes).hasSize(180);
        long sum = 0;
        for (JsonNode bucket : minutes) {
            sum += bucket.get("totalRequests").asLong();
        }
        assertThat(sum).isEqualTo(14);
        assertThat(minutes.get(1).get("totalRequests").asLong()).isEqualTo(1);
        assertThat(minutes.get(0).get("totalRequests").asLong()).isZero();
    }

    @Test
    void clientAndServiceReportsBreakDownTheirUsage() {
        JsonNode client = ok(BASE + "/clients/" + clientA + "?" + range(), viewer);
        assertThat(client.get("clientName").asString()).startsWith("Client A");
        assertThat(client.at("/summary/totalRequests").asLong()).isEqualTo(8);
        assertThat(client.at("/summary/failedRequests").asLong()).isEqualTo(3);
        assertThat(client.at("/summary/rateLimitedRequests").asLong()).isEqualTo(1);
        assertThat(client.at("/summary/latency/maxMs").asInt()).isEqualTo(300);
        assertThat(client.get("services")).hasSize(1);
        assertThat(client.at("/services/0/serviceId").asString()).isEqualTo(serviceS1);
        assertThat(client.at("/services/0/totalRequests").asLong()).isEqualTo(8);

        JsonNode service = ok(BASE + "/services/" + serviceS1 + "?" + range(), viewer);
        assertThat(service.get("routeId").asString()).isEqualTo(routeS1);
        assertThat(service.at("/summary/totalRequests").asLong()).isEqualTo(9);
        assertThat(service.get("clients")).hasSize(2);
        assertThat(service.at("/clients/0/clientId").asString()).isEqualTo(clientA);
        assertThat(service.at("/clients/1/clientId").asString()).isEqualTo(deletedClient.toString());

        // A client without traffic in the range: zeros, not an error.
        JsonNode quiet = ok(BASE + "/clients/" + clientB + "?from=" + start + "&to=" + start.plusSeconds(3600), viewer);
        assertThat(quiet.at("/summary/totalRequests").asLong()).isZero();
        assertThat(quiet.get("services")).isEmpty();

        // Unknown ids are 404 (a deleted client's logs remain visible in the overview and request list).
        assertThat(http.get(BASE + "/clients/" + deletedClient + "?" + range(), viewer).statusCode()).isEqualTo(404);
        assertThat(http.get(BASE + "/services/" + UUID.randomUUID(), viewer).statusCode()).isEqualTo(404);
    }

    @Test
    void theErrorReportCoversFailedRequestsOnly() {
        JsonNode errors = ok(BASE + "/errors?" + range(), viewer);
        assertThat(errors.get("totalRequests").asLong()).isEqualTo(14);
        assertThat(errors.get("failedRequests").asLong()).isEqualTo(5);
        assertThat(errors.get("errorRate").asDouble()).isEqualTo(0.3571);
        assertThat(counts(errors.get("outcomes"), "outcome"))
                .isEqualTo(Map.of("UPSTREAM_ERROR", 2L, "AUTH_MISSING", 2L, "RATE_LIMITED", 1L));
        assertThat(counts(errors.get("statusCodes"), "statusCode"))
                .isEqualTo(Map.of("401", 2L, "429", 1L, "502", 2L));
        assertThat(errors.get("topServices")).hasSize(1);
        assertThat(errors.at("/topServices/0/failedRequests").asLong()).isEqualTo(3);
        assertThat(errors.get("topClients")).hasSize(1);

        JsonNode forService = ok(BASE + "/errors?" + range() + "&serviceId=" + serviceS2, viewer);
        assertThat(forService.get("totalRequests").asLong()).isEqualTo(3);
        assertThat(forService.get("failedRequests").asLong()).isZero();
        assertThat(forService.get("errorRate").asDouble()).isZero();
    }

    @Test
    void requestsArePagedNewestFirstWithoutGapsOrOverlapsAndCanBeFiltered() {
        Set<String> seen = new HashSet<>();
        String previous = null;
        for (int page = 0; page < 3; page++) {
            JsonNode body = ok(BASE + "/requests?" + range() + "&size=5&page=" + page, viewer);
            assertThat(body.get("totalElements").asLong()).isEqualTo(14);
            assertThat(body.get("totalPages").asInt()).isEqualTo(3);
            for (JsonNode row : body.get("content")) {
                assertThat(seen.add(row.get("logId").asString())).isTrue();
                String timestamp = row.get("timestamp").asString();
                if (previous != null) {
                    assertThat(Instant.parse(timestamp)).isBeforeOrEqualTo(Instant.parse(previous));
                }
                previous = timestamp;
            }
        }
        assertThat(seen).hasSize(14);
        assertThat(ok(BASE + "/requests?" + range() + "&size=5&page=3", viewer).get("content")).isEmpty();

        JsonNode newest = ok(BASE + "/requests?" + range() + "&size=1", viewer).at("/content/0");
        assertThat(newest.get("outcome").asString()).isEqualTo("AUTH_MISSING");
        assertThat(newest.get("clientIp").asString()).isEqualTo("192.0.2.10");
        assertThat(newest.get("gatewayInstance").asString()).isEqualTo("it-gateway");
        assertThat(newest.has("apiKey")).isFalse();

        assertThat(total(BASE + "/requests?" + range() + "&clientId=" + clientA + "&outcome=UPSTREAM_ERROR"))
                .isEqualTo(2);
        assertThat(total(BASE + "/requests?" + range() + "&statusCode=429")).isEqualTo(1);
        assertThat(total(BASE + "/requests?" + range() + "&method=POST")).isEqualTo(3);
        assertThat(total(BASE + "/requests?" + range() + "&serviceId=" + serviceS2)).isEqualTo(3);
        assertThat(total(BASE + "/requests?" + range() + "&method=DELETE")).isZero();
    }

    @Test
    void anyAuthenticatedAdministratorCanReadButNobodyElse() {
        for (String path : List.of("/overview", "/requests", "/errors", "/clients/" + clientA,
                "/services/" + serviceS1)) {
            assertThat(http.get(BASE + path, null).statusCode()).as(path).isEqualTo(401);
            assertThat(http.get(BASE + path, "not-a-jwt").statusCode()).as(path).isEqualTo(401);
            assertThat(http.get(BASE + path, viewer).statusCode()).as(path).isEqualTo(200);
            assertThat(http.get(BASE + path, admin).statusCode()).as(path).isEqualTo(200);
        }
        // Read-only API: other methods are refused (VIEWER by role; ADMIN because no such operation exists).
        assertThat(http.send("POST", BASE + "/overview", viewer, Map.of()).statusCode()).isEqualTo(403);
        assertThat(http.send("DELETE", BASE + "/requests", viewer, null).statusCode()).isEqualTo(403);
        assertThat(http.send("DELETE", BASE + "/requests", admin, null).statusCode()).isEqualTo(405);
    }

    @Test
    void invalidParametersAreRejectedWithoutReachingTheDatabaseOrEchoingInternals() {
        Instant now = Instant.now();
        List<String> invalid = List.of(
                "/overview?from=" + end + "&to=" + start,
                "/overview?from=" + start + "&to=" + start,
                "/overview?from=" + now.minus(Duration.ofDays(40)) + "&to=" + now,
                "/overview?from=" + now + "&to=" + now.plus(Duration.ofDays(1)),
                "/overview?from=yesterday",
                "/overview?to=-1000000000-01-01T00:00:00Z",
                "/overview?from=%2B1000000000-12-31T23:59:59Z",
                "/overview?from=1970-01-01T00:00:00Z&to=1970-01-02T00:00:00Z",
                "/overview?interval=WEEK",
                "/overview?from=" + now.minus(Duration.ofDays(30)) + "&to=" + now + "&interval=MINUTE",
                "/requests?size=101",
                "/requests?size=0",
                "/requests?page=-1",
                "/requests?page=200&size=100",
                "/requests?statusCode=99",
                "/requests?statusCode=abc",
                "/requests?outcome=NOT_AN_OUTCOME",
                "/requests?method=get",
                "/requests?method=GET%27%3B%20DROP%20TABLE%20request_logs%3B--",
                "/requests?clientId=1%20OR%201%3D1",
                "/clients/not-a-uuid",
                "/services/1'%20OR%20'1'='1",
                "/errors?serviceId=xyz");
        for (String path : invalid) {
            HttpResponse<String> response = http.get(BASE + path, admin);
            assertThat(response.statusCode()).as(path).isEqualTo(400);
            assertThat(response.headers().firstValue("Content-Type")).as(path).hasValueSatisfying(
                    type -> assertThat(type).startsWith("application/problem+json"));
            assertThat(response.body()).as(path).doesNotContainIgnoringCase("sql")
                    .doesNotContainIgnoringCase("postgres").doesNotContain("Exception").doesNotContain("DROP");
        }
        // The injection attempts changed nothing.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM request_logs WHERE created_at >= ? AND created_at < ?",
                Long.class, Timestamp.from(start), Timestamp.from(end))).isEqualTo(14);
    }

    @Test
    void concurrentReadersSeeConsistentFigures() throws Exception {
        String path = BASE + "/overview?" + range() + "&interval=HOUR";
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<HttpResponse<String>>> calls = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                calls.add(() -> http.get(path, viewer));
            }
            for (Future<HttpResponse<String>> result : pool.invokeAll(calls)) {
                HttpResponse<String> response = result.get();
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(http.body(response).at("/summary/totalRequests").asLong()).isEqualTo(14);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * The analytics repository bounds every statement with JDBC's query timeout. On PostgreSQL this cancels the
     * statement, and Spring translates the cancellation to a {@link TransientDataAccessException}, which the
     * management exception handler answers with a generic {@code 503} (see {@code AnalyticsWebMvcTest}).
     */
    @Test
    void aStatementOverTheQueryTimeoutIsCancelledAsATransientFailure() {
        AnalyticsProperties oneSecond = new AnalyticsProperties(Duration.ofSeconds(1), Duration.ofHours(24),
                Duration.ofDays(31), 1500, 10_000, 10, 100, Duration.ofMinutes(5));
        AnalyticsRepository repository = new AnalyticsRepository(dataSource, oneSecond);
        NamedParameterJdbcTemplate named = (NamedParameterJdbcTemplate) ReflectionTestUtils.getField(repository, "jdbc");
        JdbcTemplate template = (JdbcTemplate) named.getJdbcOperations();
        assertThat(template.getQueryTimeout()).isEqualTo(1);

        long started = System.nanoTime();
        assertThatThrownBy(() -> template.queryForObject("SELECT pg_sleep(10)::text", String.class))
                .isInstanceOf(TransientDataAccessException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
    }

    private String range() {
        return "from=" + start + "&to=" + end;
    }

    private long total(String path) {
        return ok(path, viewer).get("totalElements").asLong();
    }

    private JsonNode ok(String path, String token) {
        HttpResponse<String> response = http.get(path, token);
        assertThat(response.statusCode()).as(path + " -> " + response.body()).isEqualTo(200);
        return http.body(response);
    }

    private static Map<String, Long> counts(JsonNode array, String key) {
        Map<String, Long> counts = new java.util.HashMap<>();
        array.forEach(node -> counts.put(node.get(key).asString(), node.get("count").asLong()));
        return counts;
    }

    private void insert(int minute, UUID clientId, UUID serviceId, String method, int status, String outcome,
            int latency, boolean degraded) {
        insertAt(start.plus(Duration.ofMinutes(minute)), clientId, serviceId, method, status, outcome, latency,
                degraded);
    }

    private void insertAt(Instant at, UUID clientId, UUID serviceId, String method, int status, String outcome,
            int latency, boolean degraded) {
        String routeId = serviceId == null ? null : serviceId.toString().equals(serviceS1) ? routeS1 : "s2";
        jdbc.update("""
                INSERT INTO request_logs (request_id, client_id, api_key_id, service_id, route_id, method, path,
                    status_code, outcome, latency_ms, rate_limit_degraded, client_ip, gateway_instance, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS inet), ?, ?)
                """, UUID.randomUUID(), clientId, clientId == null ? null : UUID.randomUUID(), serviceId, routeId,
                method, "/api/orders", status, outcome, latency, degraded, "192.0.2.10", "it-gateway",
                Timestamp.from(at));
    }

    private String create(String path, Map<String, Object> body) {
        HttpResponse<String> response = http.postJson(path, admin, body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return http.body(response).get("id").asString();
    }

    private String tokenFor(AdminRole role) {
        AdminUser user = adminUsers.saveAndFlush(new AdminUser(TestSecrets.username(role.name().toLowerCase()),
                passwordEncoder.encode(TestSecrets.password()), role));
        return tokens.issue(user).value();
    }

    private static String suffix() {
        return Long.toHexString(RANDOM.nextLong() & Long.MAX_VALUE);
    }
}
