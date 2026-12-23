package com.richasingh.apigateway.admin.observability;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.admin.support.AdminHttpClient;
import com.richasingh.apigateway.admin.support.PostgresContainerConfiguration;
import com.richasingh.apigateway.admin.support.RedisContainerConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration.BootstrapCredentials;
import com.richasingh.apigateway.admin.support.TestSecrets;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Phase 10 for admin-service over real HTTP: the management server's access rules and isolation from the admin
 * API, readiness on PostgreSQL only (liveness on neither database), the login and configuration-event metrics, and
 * the safety of the full Prometheus scrape. Pauses its containers, so its context is discarded afterwards.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresContainerConfiguration.class, RedisContainerConfiguration.class, SecurityTestConfiguration.class})
@DirtiesContext
class AdminManagementIT {

    /**
     * Every label name the admin scrape may contain; each has a bounded set of values. Besides the admin meters and
     * Spring Boot's JVM, process, HTTP-server, connection-pool and Redis-client meters: Spring Security's
     * observations (class names of filters, authentication types and failures) and Spring Data's repository
     * invocations ({@code repository} = the repository interface name).
     */
    static final Set<String> ALLOWED_LABELS = Set.of(
            "application", "result", "outcome", "status", "method", "uri", "exception", "error", "repository",
            "authentication_failure_type", "authentication_method", "authentication_request_type",
            "authentication_result_type",
            "le", "quantile",
            "area", "id", "level", "gc", "action", "cause", "pool", "compiler", "vendor", "runtime", "version",
            "main_application_class", "name", "state", "kind",
            "db_system", "db_operation", "net_transport",
            "spring_security_authentication_type", "spring_security_authorization_decision",
            "spring_security_filterchain_position", "spring_security_filterchain_size", "spring_security_object",
            "spring_security_reached_filter_name", "spring_security_reached_filter_section",
            "spring_security_authentication_method", "spring_security_principal_type");

    private static final Pattern SAMPLE = Pattern.compile("^([a-zA-Z_:][a-zA-Z0-9_:]*)(?:\\{(.*)})? (\\S+)$");
    private static final Pattern LABEL = Pattern.compile("([a-zA-Z_][a-zA-Z0-9_]*)=\"((?:[^\"\\\\]|\\\\.)*)\"");

    @LocalServerPort
    private int port;

    @LocalManagementPort
    private int managementPort;

    @Value("${admin.management.token}")
    private String managementToken;

    @Autowired
    private BootstrapCredentials bootstrap;

    @Autowired
    private JsonMapper json;

    @Autowired
    @Qualifier("redisContainer")
    private GenericContainer<?> redis;

    @Autowired
    private PostgreSQLContainer postgres;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private AdminHttpClient api;

    @BeforeEach
    void client() {
        api = new AdminHttpClient(port, json);
    }

    // ----- Access control -----

    @Test
    void probesArePublicWithTheStatusOnlyAndEverythingElseNeedsTheToken() {
        for (String probe : List.of("/actuator/health/liveness", "/actuator/health/readiness")) {
            HttpResponse<String> response = management("GET", probe, null);
            assertThat(response.statusCode()).as(probe).isEqualTo(200);
            assertThat(json.readTree(response.body()).propertyNames()).as(probe).containsExactly("status");
        }
        for (String path : List.of("/actuator/health", "/actuator/prometheus", "/actuator/health/db",
                "/actuator/health/redis", "/actuator/info", "/actuator", "/actuator/env", "/actuator/beans")) {
            HttpResponse<String> response = management("GET", path, null);
            assertThat(response.statusCode()).as(path).isEqualTo(401);
            assertThat(response.headers().firstValue("WWW-Authenticate")).as(path)
                    .hasValue("Bearer realm=\"management\"");
            assertThat(response.body()).as(path).isEmpty();
        }
    }

    @Test
    void wrongTokensOtherSchemesAndAdminTokensAreRefused() {
        String adminJwt = adminToken();
        for (String authorization : List.of("Bearer " + TestSecrets.managementToken(), "Bearer " + adminJwt,
                "Bearer ", "Basic " + managementToken, managementToken)) {
            for (String path : List.of("/actuator/prometheus", "/actuator/health", "/actuator/health/readiness")) {
                HttpResponse<String> response = management("GET", path, authorization);
                assertThat(response.statusCode()).as(path).isEqualTo(401);
                assertThat(response.body()).as(path).doesNotContain("status");
            }
        }
    }

    @Test
    void theTokenUnlocksMetricsAndDetailedHealthButNoOtherEndpoint() {
        JsonNode health = json.readTree(authorized("/actuator/health").body());
        assertThat(health.path("status").asString()).isEqualTo("UP");
        assertThat(health.path("components").propertyNames())
                .contains("db", "redis", "livenessState", "readinessState", "ping");
        JsonNode readiness = json.readTree(authorized("/actuator/health/readiness").body());
        assertThat(readiness.path("components").propertyNames()).containsExactlyInAnyOrder("readinessState", "db");
        JsonNode liveness = json.readTree(authorized("/actuator/health/liveness").body());
        assertThat(liveness.path("components").propertyNames()).containsExactly("livenessState");

        assertThat(authorized("/actuator/prometheus").body()).contains("admin_login_attempts_total");
        for (String path : List.of("/actuator/env", "/actuator/beans", "/actuator/heapdump", "/actuator/loggers",
                "/actuator/metrics", "/actuator/shutdown")) {
            assertThat(management("GET", path, bearer()).statusCode()).as(path).isEqualTo(404);
        }
        for (String method : List.of("POST", "DELETE", "PUT")) {
            assertThat(management(method, "/actuator/health", bearer()).statusCode()).as(method).isEqualTo(404);
        }
    }

    @Test
    void theAdminApiCannotBeReachedThroughTheManagementPortNorActuatorThroughTheApiPort() {
        String adminJwt = adminToken();
        assertThat(management("POST", "/api/v1/auth/login", null).statusCode()).isEqualTo(404);
        assertThat(management("GET", "/api/v1/clients", null).statusCode()).isEqualTo(404);
        assertThat(management("GET", "/api/v1/clients", bearer()).statusCode()).isEqualTo(404);
        assertThat(management("GET", "/api/v1/clients", "Bearer " + adminJwt).statusCode()).isEqualTo(401);
        assertThat(management("GET", "/v3/api-docs", bearer()).statusCode()).isEqualTo(404);

        // And the reverse: the API port serves no actuator endpoint, with any token.
        for (String token : new String[] {adminJwt, managementToken}) {
            HttpResponse<String> response = api.get("/actuator/prometheus", token);
            assertThat(response.statusCode()).isIn(401, 404);
            assertThat(response.body()).doesNotContain("jvm_");
        }
    }

    // ----- Metrics -----

    @Test
    void loginAttemptsAndConfigurationAnnouncementsAreCounted() {
        double invalid = sample("admin_login_attempts_total", Map.of("result", "invalid_credentials"));
        double success = sample("admin_login_attempts_total", Map.of("result", "success"));
        double published = sample("admin_config_events_total", Map.of("result", "published"));

        assertThat(api.login(bootstrap.username(), "wrong-password-metrics").statusCode()).isEqualTo(401);
        String adminJwt = adminToken();
        String suffix = TestSecrets.username("m").substring(2);
        HttpResponse<String> created = api.postJson("/api/v1/backend-services", adminJwt, Map.of(
                "name", "Metrics " + suffix, "routeId", "metrics-" + suffix, "pathPrefix", "/api/metrics-" + suffix,
                "targetUri", "http://10.20.0.5:8080"));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);

        assertThat(sample("admin_login_attempts_total", Map.of("result", "invalid_credentials")))
                .isEqualTo(invalid + 1);
        assertThat(sample("admin_login_attempts_total", Map.of("result", "success"))).isEqualTo(success + 1);
        assertThat(sample("admin_config_events_total", Map.of("result", "published"))).isEqualTo(published + 1);
        assertThat(sample("admin_config_events_total", Map.of("result", "failed"))).isZero();
        // Every result has its series from the start, so a dashboard shows 0, not "no data".
        for (LoginMetrics.Result result : LoginMetrics.Result.values()) {
            assertThat(samples(scrape(), s -> s.name().equals("admin_login_attempts_total")
                    && result.label().equals(s.labels().get("result")))).as(result.label()).hasSize(1);
        }
    }

    @Test
    void theCompleteScrapeContainsOnlyBoundedLabelsAndNoSensitiveValue() {
        String adminJwt = adminToken();
        api.get("/api/v1/clients?secret-query=scrape-secret", adminJwt);
        api.get("/api/v1/clients/" + java.util.UUID.randomUUID(), adminJwt);
        api.login("scrape-secret-user", "scrape-secret-password");

        String scrape = scrape();
        List<Sample> samples = samples(scrape, s -> true);
        assertThat(samples).hasSizeGreaterThan(100);
        Set<String> labelKeys = samples.stream().flatMap(s -> s.labels().keySet().stream())
                .collect(Collectors.toCollection(TreeSet::new));
        assertThat(labelKeys).as("label names in the scrape").isSubsetOf(ALLOWED_LABELS);
        assertThat(values(samples, "application")).containsExactly("admin-service");
        assertThat(values(samples, "repository")).allSatisfy(name -> assertThat(name).matches("[A-Z][A-Za-z]*Repository"));
        for (String label : List.of("authentication_failure_type", "authentication_method",
                "authentication_request_type", "authentication_result_type", "exception")) {
            assertThat(values(samples, label)).as(label).allSatisfy(name -> assertThat(name)
                    .matches("none|n/a|[A-Z][A-Za-z0-9$]*"));
        }
        assertThat(values(samples, s -> s.name().startsWith("admin_login"), "result"))
                .isSubsetOf(Set.of("success", "invalid_credentials", "locked", "throttled", "capacity",
                        "unavailable", "rejected"));
        assertThat(values(samples, s -> s.name().startsWith("admin_config_events"), "result"))
                .containsExactlyInAnyOrder("published", "failed");
        // URI labels are templates or fixed paths: no identifier, query or unmatched path.
        assertThat(values(samples, "uri")).allSatisfy(uri -> assertThat(uri)
                .matches("UNKNOWN|NOT_FOUND|REDIRECTION|root|/actuator(/[a-z]+)*(/\\{\\*?[a-zA-Z]+})?"
                        + "|/api/v1/[a-z/-]*(\\{[a-zA-Z]+}[a-z/-]*)*|/\\*\\*|/error"
                        // Fixed OpenAPI/Swagger UI paths (requested by other tests sharing this context).
                        + "|/v3/api-docs(/[a-z.-]+)?|/swagger-ui[a-z/.-]*"));

        for (String secret : List.of(managementToken, adminJwt, bootstrap.username(), bootstrap.password(),
                "scrape-secret", postgres.getJdbcUrl(), postgres.getPassword(), redis.getHost() + ":"
                        + redis.getMappedPort(6379), "127.0.0.1", "localhost", "jdbc:")) {
            assertThat(scrape).as("scrape must not contain a sensitive value").doesNotContain(secret);
        }
    }

    // ----- Health during outages -----

    @Test
    void aRedisOutageLeavesReadinessAndLivenessUp() {
        pause(redis);
        try {
            assertThat(management("GET", "/actuator/health/readiness", null).statusCode()).isEqualTo(200);
            assertThat(management("GET", "/actuator/health/liveness", null).statusCode()).isEqualTo(200);
            JsonNode health = json.readTree(management("GET", "/actuator/health", bearer()).body());
            assertThat(health.path("components").path("redis").path("status").asString()).isEqualTo("DOWN");
            assertThat(health.path("status").asString()).isEqualTo("DOWN");
        } finally {
            unpause(redis);
        }
    }

    @Test
    void aPostgresOutageMakesTheInstanceUnreadyButLeavesItLive() {
        pause(postgres);
        try {
            HttpResponse<String> readiness = management("GET", "/actuator/health/readiness", null);
            assertThat(readiness.statusCode()).isEqualTo(503);
            assertThat(json.readTree(readiness.body()).propertyNames()).containsExactly("status");
            assertThat(json.readTree(readiness.body()).path("status").asString()).isEqualTo("DOWN");
            long start = System.nanoTime();
            assertThat(management("GET", "/actuator/health/liveness", null).statusCode()).isEqualTo(200);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        } finally {
            unpause(postgres);
        }
        // Ready again once PostgreSQL is back.
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(30)).until(() ->
                management("GET", "/actuator/health/readiness", null).statusCode() == 200);
    }

    // ----- Helpers -----

    private String bearer() {
        return "Bearer " + managementToken;
    }

    private String adminToken() {
        return api.body(api.login(bootstrap.username(), bootstrap.password())).get("accessToken").asString();
    }

    private HttpResponse<String> authorized(String path) {
        HttpResponse<String> response = management("GET", path, bearer());
        assertThat(response.statusCode()).as(path).isEqualTo(200);
        return response;
    }

    private String scrape() {
        return authorized("/actuator/prometheus").body();
    }

    private HttpResponse<String> management(String method, String path, String authorization) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + managementPort + path))
                .timeout(Duration.ofSeconds(20)).method(method, HttpRequest.BodyPublishers.noBody());
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException ex) {
            throw new AssertionError("Management request failed: " + method + " " + path, ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted", ex);
        }
    }

    record Sample(String name, Map<String, String> labels, String value) {
    }

    private double sample(String name, Map<String, String> labels) {
        List<Sample> found = samples(scrape(), s -> s.name().equals(name)
                && s.labels().entrySet().containsAll(labels.entrySet()));
        assertThat(found).as(name + labels).hasSize(1);
        return Double.parseDouble(found.get(0).value());
    }

    private static List<Sample> samples(String scrape, Predicate<Sample> filter) {
        return scrape.lines().filter(line -> !line.isBlank() && !line.startsWith("#")).map(line -> {
            Matcher sample = SAMPLE.matcher(line);
            assertThat(sample.matches()).as(line).isTrue();
            Map<String, String> labels = new java.util.LinkedHashMap<>();
            if (sample.group(2) != null) {
                Matcher label = LABEL.matcher(sample.group(2));
                while (label.find()) {
                    labels.put(label.group(1), label.group(2));
                }
            }
            return new Sample(sample.group(1), labels, sample.group(3));
        }).filter(filter).toList();
    }

    private static Set<String> values(List<Sample> samples, String label) {
        return values(samples, s -> true, label);
    }

    private static Set<String> values(List<Sample> samples, Predicate<Sample> filter, String label) {
        return samples.stream().filter(filter).map(s -> s.labels().get(label)).filter(v -> v != null)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    private static void pause(GenericContainer<?> container) {
        container.getDockerClient().pauseContainerCmd(container.getContainerId()).exec();
    }

    private static void unpause(GenericContainer<?> container) {
        container.getDockerClient().unpauseContainerCmd(container.getContainerId()).exec();
    }
}
