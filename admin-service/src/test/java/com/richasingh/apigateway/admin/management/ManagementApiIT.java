package com.richasingh.apigateway.admin.management;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.admin.adminuser.AdminRole;
import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.adminuser.AdminUserRepository;
import com.richasingh.apigateway.admin.apikey.ApiKeyProperties;
import com.richasingh.apigateway.admin.auth.JwtTokenService;
import com.richasingh.apigateway.admin.client.ClientManagementService;
import com.richasingh.apigateway.admin.support.AdminHttpClient;
import com.richasingh.apigateway.admin.support.PostgresContainerConfiguration;
import com.richasingh.apigateway.admin.support.RedisContainerConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration;
import com.richasingh.apigateway.admin.support.SecurityTestConfiguration.BootstrapCredentials;
import com.richasingh.apigateway.admin.support.TestSecrets;
import com.richasingh.apigateway.common.apikey.ApiKeyGenerator;
import com.richasingh.apigateway.common.event.ConfigChangeEvent;
import com.richasingh.apigateway.common.event.ConfigChangeType;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The management API end to end: real HTTP, JWT, PostgreSQL 18.7 and Redis 8.10.5. Every test uses its own
 * randomly named resources, so the tests do not depend on each other or on their order.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresContainerConfiguration.class, RedisContainerConfiguration.class, SecurityTestConfiguration.class})
class ManagementApiIT {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String PUBLIC_TARGET = "https://203.0.113.10";

    @LocalServerPort
    private int port;

    @Autowired private BootstrapCredentials bootstrap;
    @Autowired private AdminUserRepository adminUsers;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JwtTokenService tokens;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JsonMapper json;
    @Autowired private ApiKeyProperties apiKeyProperties;
    @Autowired private RedisConnectionFactory redisConnectionFactory;
    @Autowired private StringRedisTemplate redis;
    @Autowired private ClientManagementService clientService;
    @Autowired private PlatformTransactionManager transactionManager;

    private AdminHttpClient http;
    private String admin;
    private String viewer;
    private RedisMessageListenerContainer subscriber;

    @BeforeEach
    void setUp() {
        http = new AdminHttpClient(port, json);
        admin = tokenFor(AdminRole.ADMIN);
        viewer = tokenFor(AdminRole.VIEWER);
    }

    @AfterEach
    void stopSubscriber() throws Exception {
        if (subscriber != null) {
            subscriber.stop();
            subscriber.destroy();
        }
    }

    @Test
    void anAdministratorConfiguresAClientEndToEndAndAViewerCanReadIt() {
        // The real login flow, with the bootstrap administrator.
        String token = http.body(http.login(bootstrap.username(), bootstrap.password())).get("accessToken").asString();
        String suffix = suffix();

        HttpResponse<String> createdClient = http.postJson("/api/v1/clients", token,
                Map.of("name", "Acme " + suffix, "contactEmail", "ops@acme.example"));
        assertThat(createdClient.statusCode()).isEqualTo(201);
        JsonNode client = http.body(createdClient);
        String clientId = client.get("id").asString();
        assertThat(createdClient.headers().firstValue("Location")).hasValue("/api/v1/clients/" + clientId);
        assertThat(client.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(client.get("createdBy").asString()).isNotBlank();

        String serviceId = createService(token, suffix, PUBLIC_TARGET);

        HttpResponse<String> grant = http.postJson("/api/v1/clients/" + clientId + "/access", token,
                Map.of("serviceId", serviceId));
        assertThat(grant.statusCode()).isEqualTo(201);

        HttpResponse<String> policy = http.postJson("/api/v1/rate-limits", token, Map.of("clientId", clientId,
                "serviceId", serviceId, "burstCapacity", 20, "replenishTokens", 10, "replenishPeriodSeconds", 1));
        assertThat(policy.statusCode()).isEqualTo(201);

        HttpResponse<String> key = http.postJson("/api/v1/clients/" + clientId + "/api-keys", token,
                Map.of("name", "production"));
        assertThat(key.statusCode()).isEqualTo(201);

        // The viewer sees everything except secrets.
        assertThat(http.get("/api/v1/clients/" + clientId, viewer).statusCode()).isEqualTo(200);
        JsonNode grants = http.body(http.get("/api/v1/clients/" + clientId + "/access", viewer));
        assertThat(grants.get(0).get("serviceId").asString()).isEqualTo(serviceId);
        JsonNode serviceGrants = http.body(http.get("/api/v1/backend-services/" + serviceId + "/access", viewer));
        assertThat(serviceGrants.get(0).get("clientId").asString()).isEqualTo(clientId);
        JsonNode policies = http.body(http.get("/api/v1/rate-limits?clientId=" + clientId, viewer));
        assertThat(policies.get("totalElements").asLong()).isEqualTo(1);
        assertThat(policies.get("content").get(0).get("burstCapacity").asInt()).isEqualTo(20);
        HttpResponse<String> keys = http.get("/api/v1/clients/" + clientId + "/api-keys", viewer);
        assertThat(keys.statusCode()).isEqualTo(200);
        assertThat(keys.body()).doesNotContain(http.body(key).get("apiKey").asString()).doesNotContain("keyHash");
    }

    @Test
    void theApiKeyIsReturnedOnceAndOnlyItsHmacIsStored() throws Exception {
        String clientId = createClient(admin);

        HttpResponse<String> response = http.postJson("/api/v1/clients/" + clientId + "/api-keys", admin,
                Map.of("name", "ci", "expiresAt", Instant.now().plus(Duration.ofDays(30)).toString()));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
        JsonNode created = http.body(response);
        String apiKey = created.get("apiKey").asString();
        String keyId = created.get("id").asString();
        assertThat(ApiKeyGenerator.isWellFormed(apiKey)).isTrue();
        assertThat(created.get("keyPrefix").asString()).isEqualTo(apiKey.substring(0, 12));

        Map<String, Object> row = jdbc.queryForMap("SELECT key_hash, key_prefix FROM api_keys WHERE id = ?::uuid",
                keyId);
        assertThat(row.get("key_hash")).isEqualTo(hmacSha256Hex(apiKeyProperties.pepperBytes(), apiKey));
        assertThat(row.get("key_prefix")).isEqualTo(apiKey.substring(0, 12));
        // The plaintext key is in no column of the table.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM api_keys WHERE api_keys::text LIKE ?", Long.class,
                "%" + apiKey + "%")).isZero();

        JsonNode read = http.body(http.get("/api/v1/clients/" + clientId + "/api-keys/" + keyId, admin));
        assertThat(read.has("apiKey")).isFalse();
        assertThat(read.toString()).doesNotContain(apiKey);
    }

    @Test
    void revokingAKeyIsPermanentAndAnnouncedWithItsHash() throws Exception {
        String clientId = createClient(admin);
        JsonNode created = http.body(http.postJson("/api/v1/clients/" + clientId + "/api-keys", admin,
                Map.of("name", "ci")));
        String keyId = created.get("id").asString();
        BlockingQueue<ConfigChangeEvent> events = subscribe();

        HttpResponse<String> revoked = http.postJson("/api/v1/clients/" + clientId + "/api-keys/" + keyId + "/revoke",
                admin, null);

        assertThat(revoked.statusCode()).isEqualTo(200);
        assertThat(http.body(revoked).get("status").asString()).isEqualTo("REVOKED");
        ConfigChangeEvent event = events.poll(10, TimeUnit.SECONDS);
        assertThat(event).isNotNull();
        assertThat(event.type()).isEqualTo(ConfigChangeType.API_KEY_REVOKED);
        assertThat(event.apiKeyId()).hasToString(keyId);
        assertThat(event.apiKeyHash()).isEqualTo(
                hmacSha256Hex(apiKeyProperties.pepperBytes(), created.get("apiKey").asString()));
        assertThat(http.postJson("/api/v1/clients/" + clientId + "/api-keys/" + keyId + "/revoke", admin, null)
                .statusCode()).isEqualTo(409);
    }

    @Test
    void aKeyCannotBeReachedThroughAnotherClient() {
        String owner = createClient(admin);
        String other = createClient(admin);
        String keyId = http.body(http.postJson("/api/v1/clients/" + owner + "/api-keys", admin, Map.of("name", "k")))
                .get("id").asString();

        assertThat(http.get("/api/v1/clients/" + other + "/api-keys/" + keyId, admin).statusCode()).isEqualTo(404);
        assertThat(http.postJson("/api/v1/clients/" + other + "/api-keys/" + keyId + "/revoke", admin, null)
                .statusCode()).isEqualTo(404);
        assertThat(jdbc.queryForObject("SELECT status FROM api_keys WHERE id = ?::uuid", String.class, keyId))
                .isEqualTo("ACTIVE");
    }

    @Test
    void viewerWritesAreForbiddenAndChangeNothing() {
        String clientId = createClient(admin);
        String serviceId = createService(admin, suffix(), PUBLIC_TARGET);
        long before = rowCounts();

        List<HttpResponse<String>> responses = List.of(
                http.postJson("/api/v1/clients", viewer, Map.of("name", "Viewer " + suffix())),
                http.putJson("/api/v1/clients/" + clientId, viewer, Map.of("name", "Renamed", "version", 0)),
                http.postJson("/api/v1/clients/" + clientId + "/suspend", viewer, null),
                http.delete("/api/v1/clients/" + clientId, viewer),
                http.postJson("/api/v1/clients/" + clientId + "/api-keys", viewer, Map.of("name", "k")),
                http.postJson("/api/v1/clients/" + clientId + "/access", viewer, Map.of("serviceId", serviceId)),
                http.delete("/api/v1/backend-services/" + serviceId, viewer),
                http.postJson("/api/v1/rate-limits", viewer, Map.of("clientId", clientId, "burstCapacity", 5,
                        "replenishTokens", 1, "replenishPeriodSeconds", 1)));

        assertThat(responses).extracting(HttpResponse::statusCode).containsOnly(403);
        assertThat(rowCounts()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT status FROM clients WHERE id = ?::uuid", String.class, clientId))
                .isEqualTo("ACTIVE");
        assertThat(http.get("/api/v1/clients", null).statusCode()).isEqualTo(401);
    }

    @Test
    void duplicatesAreConflictsDecidedByTheDatabase() {
        String suffix = suffix();
        assertThat(http.postJson("/api/v1/clients", admin, Map.of("name", "Dup " + suffix)).statusCode())
                .isEqualTo(201);
        HttpResponse<String> duplicateName = http.postJson("/api/v1/clients", admin,
                Map.of("name", "DUP " + suffix.toUpperCase()));
        assertThat(duplicateName.statusCode()).isEqualTo(409);
        assertThat(http.body(duplicateName).get("errors").get(0).get("field").asString()).isEqualTo("name");

        String serviceId = createService(admin, suffix, PUBLIC_TARGET);
        Map<String, Object> samePrefix = Map.of("name", "Other " + suffix, "routeId", "other-" + suffix,
                "pathPrefix", "/api/svc-" + suffix, "targetUri", PUBLIC_TARGET);
        assertThat(http.postJson("/api/v1/backend-services", admin, samePrefix).statusCode()).isEqualTo(409);

        String clientId = createClient(admin);
        assertThat(http.postJson("/api/v1/clients/" + clientId + "/access", admin, Map.of("serviceId", serviceId))
                .statusCode()).isEqualTo(201);
        assertThat(http.postJson("/api/v1/clients/" + clientId + "/access", admin, Map.of("serviceId", serviceId))
                .statusCode()).isEqualTo(409);

        // Client-only scope twice: the NULL service id still counts as the same scope (NULLS NOT DISTINCT).
        Map<String, Object> clientOnly = Map.of("clientId", clientId, "burstCapacity", 5, "replenishTokens", 1,
                "replenishPeriodSeconds", 1);
        assertThat(http.postJson("/api/v1/rate-limits", admin, clientOnly).statusCode()).isEqualTo(201);
        assertThat(http.postJson("/api/v1/rate-limits", admin, clientOnly).statusCode()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM rate_limit_configs WHERE client_id = ?::uuid",
                Long.class, clientId)).isEqualTo(1);
    }

    @Test
    void anUpdateWithAStaleVersionIsAConflictAndChangesNothing() {
        String clientId = createClient(admin);

        HttpResponse<String> first = http.putJson("/api/v1/clients/" + clientId, admin,
                Map.of("name", "Renamed " + suffix(), "version", 0));
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(http.body(first).get("version").asLong()).isEqualTo(1);

        String nameAfterFirst = http.body(first).get("name").asString();
        HttpResponse<String> stale = http.putJson("/api/v1/clients/" + clientId, admin,
                Map.of("name", "Lost update " + suffix(), "version", 0));
        assertThat(stale.statusCode()).isEqualTo(409);
        assertThat(http.body(http.get("/api/v1/clients/" + clientId, admin)).get("name").asString())
                .isEqualTo(nameAfterFirst);
    }

    @Test
    void deletingAClientRemovesItsKeysGrantsAndPolicies() {
        String clientId = createClient(admin);
        String serviceId = createService(admin, suffix(), PUBLIC_TARGET);
        http.postJson("/api/v1/clients/" + clientId + "/api-keys", admin, Map.of("name", "k"));
        http.postJson("/api/v1/clients/" + clientId + "/access", admin, Map.of("serviceId", serviceId));
        http.postJson("/api/v1/rate-limits", admin, Map.of("clientId", clientId, "burstCapacity", 5,
                "replenishTokens", 1, "replenishPeriodSeconds", 1));

        assertThat(http.delete("/api/v1/clients/" + clientId, admin).statusCode()).isEqualTo(204);

        assertThat(http.get("/api/v1/clients/" + clientId, admin).statusCode()).isEqualTo(404);
        for (String table : List.of("api_keys", "client_service_access", "rate_limit_configs")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE client_id = ?::uuid",
                    Long.class, clientId)).as(table).isZero();
        }
        // The service itself is untouched.
        assertThat(http.get("/api/v1/backend-services/" + serviceId, admin).statusCode()).isEqualTo(200);
    }

    @Test
    void targetUrlsAreCheckedAgainstTheSsrfPolicyAtWriteTime() {
        for (String unsafe : List.of("http://127.0.0.1:8080", "http://169.254.169.254", "http://10.30.0.1:8080",
                "https://[::1]", "http://localhost:8080", "ftp://203.0.113.10", "https://203.0.113.10:22",
                "https://0x7f000001")) {
            String suffix = suffix();
            HttpResponse<String> response = http.postJson("/api/v1/backend-services", admin, Map.of(
                    "name", "Unsafe " + suffix, "routeId", "unsafe-" + suffix, "pathPrefix", "/api/unsafe-" + suffix,
                    "targetUri", unsafe));
            assertThat(response.statusCode()).as(unsafe).isEqualTo(400);
            assertThat(http.body(response).get("errors").get(0).get("field").asString()).isEqualTo("targetUri");
            assertThat(response.body()).as(unsafe).doesNotContain(unsafe);
        }

        // The allowlisted private range (apigw.ssrf.allowed-cidrs) is accepted.
        String serviceId = createService(admin, suffix(), "http://10.20.0.5:8080");

        // An update is checked again.
        JsonNode service = http.body(http.get("/api/v1/backend-services/" + serviceId, admin));
        Map<String, Object> update = updateBody(service);
        update.put("targetUri", "http://10.30.0.9:8080");
        assertThat(http.putJson("/api/v1/backend-services/" + serviceId, admin, update).statusCode()).isEqualTo(400);
        assertThat(jdbc.queryForObject("SELECT target_uri FROM backend_services WHERE id = ?::uuid", String.class,
                serviceId)).isEqualTo("http://10.20.0.5:8080");
    }

    @Test
    void referencesToMissingResourcesAndMissingScopesAreRejected() {
        String clientId = createClient(admin);
        UUID missing = UUID.randomUUID();

        assertThat(http.postJson("/api/v1/clients/" + clientId + "/access", admin, Map.of("serviceId", missing))
                .statusCode()).isEqualTo(422);
        assertThat(http.postJson("/api/v1/clients/" + missing + "/access", admin, Map.of("serviceId", missing))
                .statusCode()).isEqualTo(404);
        assertThat(http.postJson("/api/v1/rate-limits", admin, Map.of("clientId", missing, "burstCapacity", 5,
                "replenishTokens", 1, "replenishPeriodSeconds", 1)).statusCode()).isEqualTo(422);
        HttpResponse<String> noScope = http.postJson("/api/v1/rate-limits", admin, Map.of("burstCapacity", 5,
                "replenishTokens", 1, "replenishPeriodSeconds", 1));
        assertThat(noScope.statusCode()).isEqualTo(400);
        assertThat(http.body(noScope).get("errors").get(0).get("field").asString()).isEqualTo("scope");
        assertThat(http.get("/api/v1/clients/" + missing + "/api-keys", admin).statusCode()).isEqualTo(404);
    }

    @Test
    void committedChangesAreAnnouncedWithIncreasingVersions() throws Exception {
        String clientId = createClient(admin);
        String serviceId = createService(admin, suffix(), PUBLIC_TARGET);
        BlockingQueue<ConfigChangeEvent> events = subscribe();

        http.postJson("/api/v1/clients/" + clientId + "/suspend", admin, null);
        http.postJson("/api/v1/clients/" + clientId + "/access", admin, Map.of("serviceId", serviceId));
        http.postJson("/api/v1/rate-limits", admin, Map.of("serviceId", serviceId, "burstCapacity", 5,
                "replenishTokens", 1, "replenishPeriodSeconds", 1));

        List<ConfigChangeEvent> received = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            ConfigChangeEvent event = events.poll(10, TimeUnit.SECONDS);
            assertThat(event).as("event %d", i).isNotNull();
            received.add(event);
        }
        assertThat(received).extracting(ConfigChangeEvent::type).containsExactly(ConfigChangeType.CLIENT_CHANGED,
                ConfigChangeType.ACCESS_CHANGED, ConfigChangeType.RATE_LIMITS_CHANGED);
        assertThat(received.get(1).version()).isGreaterThan(received.get(0).version());
        assertThat(received.get(2).version()).isGreaterThan(received.get(1).version());
        assertThat(Long.parseLong(redis.opsForValue().get(ConfigChangeEvent.VERSION_KEY)))
                .isGreaterThanOrEqualTo(received.get(2).version());
    }

    @Test
    void aRolledBackChangeIsNeverAnnounced() throws Exception {
        String clientId = createClient(admin);
        BlockingQueue<ConfigChangeEvent> events = subscribe();

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            clientService.suspend(UUID.fromString(clientId));
            status.setRollbackOnly();
        });

        assertThat(events.poll(1500, TimeUnit.MILLISECONDS)).isNull();
        assertThat(jdbc.queryForObject("SELECT status FROM clients WHERE id = ?::uuid", String.class, clientId))
                .isEqualTo("ACTIVE");
        // Positive control: the same change, committed, is announced.
        http.postJson("/api/v1/clients/" + clientId + "/suspend", admin, null);
        ConfigChangeEvent event = events.poll(10, TimeUnit.SECONDS);
        assertThat(event).isNotNull();
        assertThat(event.clientId()).hasToString(clientId);
    }

    @Test
    void listsArePagedWithAStableOrder() {
        for (int i = 0; i < 3; i++) {
            createClient(admin);
        }

        JsonNode first = http.body(http.get("/api/v1/clients?page=0&size=2", viewer));
        JsonNode second = http.body(http.get("/api/v1/clients?page=1&size=2", viewer));

        long total = first.get("totalElements").asLong();
        assertThat(total).isGreaterThanOrEqualTo(3);
        assertThat(first.get("size").asInt()).isEqualTo(2);
        assertThat(first.get("content").size()).isEqualTo(2);
        assertThat(first.get("totalPages").asInt()).isEqualTo((int) ((total + 1) / 2));
        assertThat(second.get("page").asInt()).isEqualTo(1);
        // A fixed sort (name, then id) means consecutive pages never overlap.
        List<String> firstIds = new ArrayList<>();
        first.get("content").forEach(item -> firstIds.add(item.get("id").asString()));
        second.get("content").forEach(item -> assertThat(firstIds).doesNotContain(item.get("id").asString()));
        assertThat(http.get("/api/v1/clients?size=101", viewer).statusCode()).isEqualTo(400);
        assertThat(http.get("/api/v1/clients?status=SUSPENDED&size=100", viewer).statusCode()).isEqualTo(200);
    }

    @Test
    void theOpenApiDocumentNeedsATokenAndDescribesTheManagementApi() {
        assertThat(http.get("/v3/api-docs", null).statusCode()).isEqualTo(401);

        HttpResponse<String> docs = http.get("/v3/api-docs", viewer);

        assertThat(docs.statusCode()).isEqualTo(200);
        JsonNode paths = http.body(docs).get("paths");
        assertThat(paths.has("/api/v1/clients")).isTrue();
        assertThat(paths.has("/api/v1/clients/{clientId}/api-keys")).isTrue();
        assertThat(paths.has("/api/v1/backend-services")).isTrue();
        assertThat(paths.has("/api/v1/rate-limits")).isTrue();
        assertThat(paths.has("/api/v1/auth/login")).isTrue();
        assertThat(http.body(docs).get("components").get("securitySchemes").has("bearer-jwt")).isTrue();
        assertThat(docs.body()).doesNotContain("/actuator");
    }

    // ---------------------------------------------------------------- helpers

    private String tokenFor(AdminRole role) {
        AdminUser user = adminUsers.saveAndFlush(new AdminUser(TestSecrets.username(role.name().toLowerCase()),
                passwordEncoder.encode(TestSecrets.password()), role));
        return tokens.issue(user).value();
    }

    private String createClient(String token) {
        HttpResponse<String> response = http.postJson("/api/v1/clients", token, Map.of("name", "Client " + suffix()));
        assertThat(response.statusCode()).isEqualTo(201);
        return http.body(response).get("id").asString();
    }

    private String createService(String token, String suffix, String targetUri) {
        HttpResponse<String> response = http.postJson("/api/v1/backend-services", token, Map.of(
                "name", "Service " + suffix, "routeId", "svc-" + suffix, "pathPrefix", "/api/svc-" + suffix,
                "targetUri", targetUri));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return http.body(response).get("id").asString();
    }

    private static Map<String, Object> updateBody(JsonNode service) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", service.get("name").asString());
        body.put("pathPrefix", service.get("pathPrefix").asString());
        body.put("targetUri", service.get("targetUri").asString());
        body.put("stripPrefix", service.get("stripPrefix").asInt());
        body.put("connectTimeoutMs", service.get("connectTimeoutMs").asInt());
        body.put("responseTimeoutMs", service.get("responseTimeoutMs").asInt());
        body.put("retryEnabled", service.get("retryEnabled").asBoolean());
        body.put("rateLimitFailMode", service.get("rateLimitFailMode").asString());
        body.put("enabled", service.get("enabled").asBoolean());
        body.put("version", service.get("version").asLong());
        return body;
    }

    private long rowCounts() {
        return jdbc.queryForObject("SELECT (SELECT count(*) FROM clients) + (SELECT count(*) FROM api_keys)"
                + " + (SELECT count(*) FROM backend_services) + (SELECT count(*) FROM client_service_access)"
                + " + (SELECT count(*) FROM rate_limit_configs)", Long.class);
    }

    /**
     * Subscribes to the config-events channel and waits until the subscription is live (a probe message comes
     * back), so no event published afterwards can be missed.
     */
    private BlockingQueue<ConfigChangeEvent> subscribe() throws InterruptedException {
        BlockingQueue<String> raw = new LinkedBlockingQueue<>();
        subscriber = new RedisMessageListenerContainer();
        subscriber.setConnectionFactory(redisConnectionFactory);
        subscriber.addMessageListener((message, pattern) ->
                raw.add(new String(message.getBody(), StandardCharsets.UTF_8)), new ChannelTopic(ConfigChangeEvent.CHANNEL));
        subscriber.afterPropertiesSet();
        subscriber.start();

        String probe = "probe-" + suffix();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        boolean live = false;
        while (!live && System.nanoTime() < deadline) {
            redis.convertAndSend(ConfigChangeEvent.CHANNEL, probe);
            String received = raw.poll(200, TimeUnit.MILLISECONDS);
            live = probe.equals(received);
        }
        assertThat(live).as("Redis subscription became active").isTrue();
        raw.clear();

        BlockingQueue<ConfigChangeEvent> events = new LinkedBlockingQueue<>();
        subscriber.addMessageListener((message, pattern) -> {
            String body = new String(message.getBody(), StandardCharsets.UTF_8);
            if (!body.startsWith("probe-")) {
                events.add(json.readValue(body, ConfigChangeEvent.class));
            }
        }, new ChannelTopic(ConfigChangeEvent.CHANNEL));
        // Late probes from the loop above are ignored by the filter.
        return events;
    }

    private static String hmacSha256Hex(byte[] key, String value) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static String suffix() {
        byte[] bytes = new byte[4];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
