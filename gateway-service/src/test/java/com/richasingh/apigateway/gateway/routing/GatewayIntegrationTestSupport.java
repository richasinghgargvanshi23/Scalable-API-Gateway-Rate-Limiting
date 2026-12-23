package com.richasingh.apigateway.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.common.apikey.ApiKeyGenerator;
import com.richasingh.apigateway.common.apikey.ApiKeyHasher;
import com.richasingh.apigateway.common.apikey.GeneratedApiKey;
import com.richasingh.apigateway.common.event.ConfigChangeEvent;
import com.richasingh.apigateway.common.event.ConfigChangeType;
import com.richasingh.apigateway.gateway.auth.AccessGrantCache;
import com.richasingh.apigateway.gateway.auth.CredentialCache;
import com.richasingh.apigateway.gateway.ratelimit.RateLimitPolicyStore;
import com.richasingh.apigateway.gateway.ssrf.FakeDnsResolverGroup;
import io.netty.resolver.AddressResolverGroup;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shared setup of the gateway integration tests: real PostgreSQL (schema from the admin-service Flyway migrations)
 * and Redis containers, stub backends on loopback, a scripted DNS behind the connection-time SSRF check, and
 * helpers that write configuration rows the way admin-service would.
 *
 * <ul>
 *   <li>Every routed request needs an API key (Phase 7). {@link #client()} sends the key of a test client that
 *       {@link #writeRoutes} grants every backend service it writes, so routing tests need no extra setup.
 *       {@link #anonymousClient()} sends none.</li>
 *   <li>{@link #publish} announces a change exactly as admin-service does ({@code INCR} of the version counter, then
 *       {@code PUBLISH} of a {@link ConfigChangeEvent}).</li>
 *   <li>Loopback backends need {@code apigw.ssrf.allow-loopback=true}, the development opt-in; link-local, metadata
 *       and private addresses stay blocked, which the SSRF tests rely on.</li>
 *   <li>Cache TTL (5 s) and version-poll interval (500 ms) are shortened so propagation bounds can be tested
 *       quickly. The failed-attempt throttle limit is raised so tests do not throttle each other; the throttle is
 *       tested with its own limit by {@code GatewayMultiInstanceIT}.</li>
 * </ul>
 *
 * <p>All test classes share one application context (identical configuration), and the containers live for the
 * whole test JVM.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "apigw.ssrf.allow-http=true",
        "apigw.ssrf.allow-loopback=true",
        // Tests reload routes explicitly; the timer must not interfere.
        "gateway.routing.refresh-interval=1h",
        "gateway.resilience.circuit-breaker.sliding-window-size=4",
        "gateway.resilience.circuit-breaker.minimum-number-of-calls=4",
        "gateway.resilience.circuit-breaker.wait-duration-in-open-state=60s",
        "spring.cloud.gateway.server.webflux.httpclient.connect-timeout=1000",
        "gateway.auth.api-key-pepper=" + GatewayIntegrationTestSupport.TEST_PEPPER,
        // Phase 10: the management server on a random port of its own, opened with the test token.
        "management.server.port=0",
        "gateway.management.token=" + GatewayIntegrationTestSupport.TEST_MANAGEMENT_TOKEN,
        "gateway.auth.cache-ttl=" + GatewayIntegrationTestSupport.TEST_CACHE_TTL,
        "gateway.auth.negative-cache-ttl=" + GatewayIntegrationTestSupport.TEST_CACHE_TTL,
        "gateway.auth.throttle.max-failures=1000",
        "gateway.config-events.version-poll-interval=500ms",
        "gateway.config-events.missed-event-grace=300ms",
        // Requests matching no stored policy are not limited here, so earlier phases' tests are unaffected; rate
        // limiting is tested with explicit policies (and the default policy in its own context).
        "gateway.rate-limit.default-policy.enabled=false",
        "gateway.rate-limit.circuit-breaker.wait-duration-in-open-state=1s",
        "gateway.rate-limit.circuit-breaker.minimum-number-of-calls=3",
        "gateway.rate-limit.circuit-breaker.sliding-window-size=5",
        // Request logs (Phase 9): short intervals so tests see rows quickly and recover fast after an outage.
        "gateway.request-log.instance-id=it-gateway",
        "gateway.request-log.flush-interval=100ms",
        "gateway.request-log.insert-timeout=2s",
        "gateway.request-log.retry-initial-backoff=100ms",
        "gateway.request-log.retry-max-backoff=500ms"})
@Import(GatewayIntegrationTestSupport.FakeDnsConfiguration.class)
public abstract class GatewayIntegrationTestSupport {

    /** Test-only pepper (Base64 of a fixed 54-byte text); production values come from {@code API_KEY_PEPPER}. */
    public static final String TEST_PEPPER =
            "Z2F0ZXdheS1pbnRlZ3JhdGlvbi10ZXN0cy1wZXBwZXItbm90LWZvci1wcm9kdWN0aW9uLXVzZQ==";
    public static final String TEST_CACHE_TTL = "5s";
    /** Test-only management token (Base64 of a fixed 48-byte text); production uses GATEWAY_MANAGEMENT_TOKEN. */
    public static final String TEST_MANAGEMENT_TOKEN =
            "Z2F0ZXdheS1tYW5hZ2VtZW50LXRva2VuLWZvci10ZXN0cy1vbmx5LTEyMzQ1Njc4OQ==";

    public static final ApiKeyHasher HASHER = new ApiKeyHasher(Base64.getDecoder().decode(TEST_PEPPER));
    private static final ApiKeyGenerator GENERATOR = new ApiKeyGenerator();

    public static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18.7"));
    public static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:8.10.5"))
            .withExposedPorts(6379);

    public static final FakeDnsResolverGroup DNS = new FakeDnsResolverGroup();
    public static final StubBackend STUB;
    public static final StubBackend OTHER_STUB;
    /** A raw-socket backend that resets or closes connections on purpose (transport-failure tests). */
    public static final DroppingBackend DROPPING;
    /** A port with nothing listening (connection refused). */
    public static final int CLOSED_PORT;
    /** Port for the demo-backend process started by the end-to-end test. */
    public static final int DEMO_PORT;

    /** The client every route written by {@link #writeRoutes} is granted to, and its key (used by {@link #client()}). */
    public static final UUID ROUTING_CLIENT_ID;
    public static final IssuedKey ROUTING_KEY;

    static {
        POSTGRES.start();
        REDIS.start();
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        try {
            STUB = new StubBackend();
            OTHER_STUB = new StubBackend();
            DROPPING = new DroppingBackend();
            CLOSED_PORT = freePort();
            DEMO_PORT = freePort();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        ROUTING_CLIENT_ID = insertClient("routing-tests");
        ROUTING_KEY = issueKey(ROUTING_CLIENT_ID);
    }

    @DynamicPropertySource
    static void connectionProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.r2dbc.url", GatewayIntegrationTestSupport::r2dbcUrl);
        registry.add("spring.r2dbc.username", POSTGRES::getUsername);
        registry.add("spring.r2dbc.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("apigw.ssrf.allowed-ports", GatewayIntegrationTestSupport::allowedPorts);
    }

    public static String r2dbcUrl() {
        return "r2dbc:postgresql://%s:%d/%s".formatted(POSTGRES.getHost(), POSTGRES.getFirstMappedPort(),
                POSTGRES.getDatabaseName());
    }

    public static String allowedPorts() {
        return "80,443,%d,%d,%d,%d,%d".formatted(STUB.port(), OTHER_STUB.port(), CLOSED_PORT, DEMO_PORT,
                DROPPING.port());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FakeDnsConfiguration {

        /** Replaces the real DNS client behind the validating resolver; the SSRF check itself is the real one. */
        @Bean(destroyMethod = "")
        @Primary
        AddressResolverGroup<InetSocketAddress> fakeBackendDns() {
            return DNS;
        }
    }

    @LocalServerPort
    protected int gatewayPort;

    @LocalManagementPort
    protected int managementPort;

    @Autowired
    protected RouteLocator routeLocator;

    @Autowired
    protected RouteRefreshScheduler routeRefresher;

    @Autowired
    protected CredentialCache credentialCache;

    @Autowired
    protected AccessGrantCache accessGrantCache;

    @Autowired
    protected ReactiveStringRedisTemplate redis;

    @Autowired
    protected JsonMapper json;

    @Autowired
    protected RateLimitPolicyStore rateLimitPolicies;

    // ----- HTTP clients -----

    /** Sends the routing test client's valid API key with every request. */
    protected WebTestClient client() {
        return clientWithKey(ROUTING_KEY.value());
    }

    protected WebTestClient clientWithKey(String apiKey) {
        return anonymousClient().mutate().defaultHeader("X-API-Key", apiKey).build();
    }

    protected WebTestClient anonymousClient() {
        return WebTestClient.bindToServer()
                .baseUrl(gatewayUrl())
                .responseTimeout(Duration.ofSeconds(20))
                .build();
    }

    protected String gatewayUrl() {
        return "http://127.0.0.1:" + gatewayPort;
    }

    protected String managementUrl() {
        return "http://127.0.0.1:" + managementPort;
    }

    /** A client of the management server without credentials. */
    protected WebTestClient managementClient() {
        return WebTestClient.bindToServer()
                .baseUrl(managementUrl())
                .responseTimeout(Duration.ofSeconds(20))
                .build();
    }

    /** A client of the management server that presents the management token. */
    protected WebTestClient authorizedManagementClient() {
        return managementClient().mutate()
                .defaultHeader("Authorization", "Bearer " + TEST_MANAGEMENT_TOKEN)
                .build();
    }

    /** The full Prometheus scrape, read with the management token. */
    protected String scrape() {
        return authorizedManagementClient().get().uri("/actuator/prometheus").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();
    }

    // ----- Routes -----

    /** A {@code backend_services} row; {@link #route} gives the defaults. */
    public record RouteRow(String routeId, String prefix, String target, int stripPrefix, int connectTimeoutMs,
                           int responseTimeoutMs, boolean retry, boolean enabled, String rateLimitFailMode) {

        public RouteRow strip(int parts) {
            return new RouteRow(routeId, prefix, target, parts, connectTimeoutMs, responseTimeoutMs, retry, enabled,
                    rateLimitFailMode);
        }

        public RouteRow responseTimeout(int millis) {
            return new RouteRow(routeId, prefix, target, stripPrefix, connectTimeoutMs, millis, retry, enabled,
                    rateLimitFailMode);
        }

        public RouteRow connectTimeout(int millis) {
            return new RouteRow(routeId, prefix, target, stripPrefix, millis, responseTimeoutMs, retry, enabled,
                    rateLimitFailMode);
        }

        public RouteRow retry(boolean value) {
            return new RouteRow(routeId, prefix, target, stripPrefix, connectTimeoutMs, responseTimeoutMs, value,
                    enabled, rateLimitFailMode);
        }

        public RouteRow disabled() {
            return new RouteRow(routeId, prefix, target, stripPrefix, connectTimeoutMs, responseTimeoutMs, retry,
                    false, rateLimitFailMode);
        }

        /** {@code rate_limit_fail_mode = CLOSED}: 503 instead of an unchecked request while Redis is unavailable. */
        public RouteRow failClosed() {
            return new RouteRow(routeId, prefix, target, stripPrefix, connectTimeoutMs, responseTimeoutMs, retry,
                    enabled, "CLOSED");
        }
    }

    public static RouteRow route(String routeId, String prefix, String target) {
        return new RouteRow(routeId, prefix, target, 0, 2_000, 5_000, false, true, "OPEN");
    }

    /**
     * Replaces all backend services with the given rows and waits until the gateway routes exactly the given
     * route ids (rows the gateway must refuse are written but not expected). Cached grants are dropped, because
     * the services get new ids.
     */
    protected void givenRoutes(Set<String> expectedRouteIds, RouteRow... rows) {
        writeRoutes(rows);
        accessGrantCache.evictAll();
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
            routeRefresher.refreshNow();
            assertThat(currentRouteIds()).isEqualTo(expectedRouteIds);
            // Rewritten services get new ids under the same route ids: wait for routes built from the new rows,
            // or a request could still use the previous route and be refused for a service that no longer exists.
            assertThat(currentRouteServiceIds()).isEqualTo(databaseServiceIds(expectedRouteIds));
        });
    }

    private Map<String, String> currentRouteServiceIds() {
        return routeLocator.getRoutes()
                .collectMap(Route::getId, route -> String.valueOf(
                        route.getMetadata().get(BackendRouteFactory.SERVICE_ID_METADATA)))
                .block(Duration.ofSeconds(5));
    }

    private static Map<String, String> databaseServiceIds(Set<String> routeIds) {
        return routeIds.stream().collect(Collectors.toMap(routeId -> routeId, routeId -> serviceId(routeId).toString()));
    }

    protected void givenRoutes(RouteRow... rows) {
        givenRoutes(Arrays.stream(rows).filter(RouteRow::enabled).map(RouteRow::routeId)
                .collect(Collectors.toSet()), rows);
    }

    /**
     * Replaces all backend services (and with them all access grants) with the given rows, grants every one of
     * them to the routing test client, and does not ask the gateway to reload.
     */
    public static void writeRoutes(RouteRow... rows) {
        try (Connection connection = connection()) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("TRUNCATE backend_services CASCADE");
            }
            String insert = "INSERT INTO backend_services (name, route_id, path_prefix, target_uri, strip_prefix, "
                    + "connect_timeout_ms, response_timeout_ms, retry_enabled, enabled, rate_limit_fail_mode) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            for (RouteRow row : rows) {
                try (PreparedStatement statement = connection.prepareStatement(insert)) {
                    statement.setString(1, row.routeId() + " service");
                    statement.setString(2, row.routeId());
                    statement.setString(3, row.prefix());
                    statement.setString(4, row.target());
                    statement.setShort(5, (short) row.stripPrefix());
                    statement.setInt(6, row.connectTimeoutMs());
                    statement.setInt(7, row.responseTimeoutMs());
                    statement.setBoolean(8, row.retry());
                    statement.setBoolean(9, row.enabled());
                    statement.setString(10, row.rateLimitFailMode());
                    statement.executeUpdate();
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO client_service_access (client_id, service_id) SELECT ?, id FROM backend_services")) {
                statement.setObject(1, ROUTING_CLIENT_ID);
                statement.executeUpdate();
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    protected Set<String> currentRouteIds() {
        return routeLocator.getRoutes().map(Route::getId).collect(Collectors.toSet()).block(Duration.ofSeconds(5));
    }

    // ----- Clients, keys and grants, written as admin-service would -----

    /** A key as admin-service issues it: the raw value (shown once), its id and its stored hash. */
    public record IssuedKey(String value, UUID id, String hash) {
    }

    /** A new ACTIVE client with a unique name. */
    public static UUID insertClient(String namePrefix) {
        UUID id = UUID.randomUUID();
        update("INSERT INTO clients (id, name, status) VALUES (?, ?, 'ACTIVE')", id,
                namePrefix + "-" + id.toString().substring(0, 8));
        return id;
    }

    public static IssuedKey issueKey(UUID clientId) {
        return issueKey(clientId, null);
    }

    /** An ACTIVE key; {@code expiresAt} may be in the past (the row is then backdated so the schema accepts it). */
    public static IssuedKey issueKey(UUID clientId, Instant expiresAt) {
        GeneratedApiKey generated = GENERATOR.generate();
        UUID id = UUID.randomUUID();
        String hash = HASHER.hash(generated.value());
        Instant createdAt = expiresAt == null || expiresAt.isAfter(Instant.now())
                ? Instant.now() : expiresAt.minus(Duration.ofHours(1));
        update("INSERT INTO api_keys (id, client_id, name, key_prefix, key_hash, expires_at, created_at) "
                        + "VALUES (?, ?, 'test key', ?, ?, ?, ?)", id, clientId, generated.displayPrefix(), hash,
                expiresAt == null ? null : Timestamp.from(expiresAt), Timestamp.from(createdAt));
        return new IssuedKey(generated.value(), id, hash);
    }

    public static void revokeKeyInDatabase(UUID apiKeyId) {
        update("UPDATE api_keys SET status = 'REVOKED', revoked_at = now() WHERE id = ?", apiKeyId);
    }

    public static void setClientStatus(UUID clientId, String status) {
        update("UPDATE clients SET status = ? WHERE id = ?", status, clientId);
    }

    public static void grant(UUID clientId, String routeId) {
        update("INSERT INTO client_service_access (client_id, service_id) "
                + "SELECT ?, id FROM backend_services WHERE route_id = ?", clientId, routeId);
    }

    public static void revokeGrant(UUID clientId, String routeId) {
        update("DELETE FROM client_service_access WHERE client_id = ? AND service_id = "
                + "(SELECT id FROM backend_services WHERE route_id = ?)", clientId, routeId);
    }

    public static void setServiceEnabled(String routeId, boolean enabled) {
        update("UPDATE backend_services SET enabled = ? WHERE route_id = ?", enabled, routeId);
    }

    public static UUID serviceId(String routeId) {
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT id FROM backend_services WHERE route_id = ?")) {
            statement.setString(1, routeId);
            try (ResultSet rows = statement.executeQuery()) {
                assertThat(rows.next()).as("service %s exists", routeId).isTrue();
                return rows.getObject(1, UUID.class);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void update(String sql, Object... parameters) {
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            statement.executeUpdate();
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static Connection connection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // ----- Configuration events, published as admin-service does -----

    /** {@code INCR apigw:config:version}, then {@code PUBLISH} the event with that version. */
    protected void publish(ConfigChangeType type, UUID clientId, UUID serviceId, UUID apiKeyId, String apiKeyHash) {
        long version = redis.opsForValue().increment(ConfigChangeEvent.VERSION_KEY).block(Duration.ofSeconds(5));
        ConfigChangeEvent event = new ConfigChangeEvent(type, version, clientId, serviceId, apiKeyId, apiKeyHash,
                Instant.now());
        redis.convertAndSend(ConfigChangeEvent.CHANNEL, json.writeValueAsString(event)).block(Duration.ofSeconds(5));
    }

    /** A committed change whose event is lost: only the version counter moves. */
    protected void bumpVersionWithoutEvent() {
        redis.opsForValue().increment(ConfigChangeEvent.VERSION_KEY).block(Duration.ofSeconds(5));
    }

    // ----- Rate-limit policies, written as admin-service would -----

    /** A {@code rate_limit_configs} row; {@code null} client or service means "any". */
    public static UUID insertPolicy(UUID clientId, UUID serviceId, int burstCapacity, int replenishTokens,
                                    int replenishPeriodSeconds) {
        UUID id = UUID.randomUUID();
        update("INSERT INTO rate_limit_configs (id, client_id, service_id, burst_capacity, replenish_tokens, "
                + "replenish_period_seconds) VALUES (?, ?, ?, ?, ?, ?)", id, clientId, serviceId, burstCapacity,
                replenishTokens, replenishPeriodSeconds);
        return id;
    }

    public static void updatePolicy(UUID policyId, int burstCapacity, int replenishTokens, int replenishPeriodSeconds) {
        update("UPDATE rate_limit_configs SET burst_capacity = ?, replenish_tokens = ?, replenish_period_seconds = ?, "
                + "version = version + 1 WHERE id = ?", burstCapacity, replenishTokens, replenishPeriodSeconds,
                policyId);
    }

    public static void setPolicyEnabled(UUID policyId, boolean enabled) {
        update("UPDATE rate_limit_configs SET enabled = ? WHERE id = ?", enabled, policyId);
    }

    public static void deletePolicy(UUID policyId) {
        update("DELETE FROM rate_limit_configs WHERE id = ?", policyId);
    }

    public static void deleteAllPolicies() {
        update("DELETE FROM rate_limit_configs");
    }

    public static void setFailMode(String routeId, String failMode) {
        update("UPDATE backend_services SET rate_limit_fail_mode = ? WHERE route_id = ?", failMode, routeId);
    }

    /** Publishes {@code RATE_LIMITS_CHANGED} as admin-service does and waits until the gateway has reloaded. */
    protected void rateLimitsChanged(UUID clientId, UUID serviceId) {
        // Only a load that started after the change was committed is certain to contain it.
        long started = rateLimitPolicies.startedLoads();
        publish(ConfigChangeType.RATE_LIMITS_CHANGED, clientId, serviceId, null, null);
        await().atMost(Duration.ofSeconds(10)).until(() -> rateLimitPolicies.includesChangesBefore(started));
    }

    /** Removes every token bucket, so each test starts with full buckets. */
    protected void deleteRateLimitBuckets() {
        redis.keys("apigw:rl:*").flatMap(redis::delete).then().block(Duration.ofSeconds(5));
    }

    protected void evictAuthCaches() {
        credentialCache.evictAll();
        accessGrantCache.evictAll();
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
