package com.richasingh.apigateway.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.common.event.ConfigChangeType;
import com.richasingh.apigateway.gateway.routing.GatewayIntegrationTestSupport;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.client.WebClient;
import org.testcontainers.containers.GenericContainer;
import reactor.core.publisher.Flux;
import tools.jackson.databind.node.ObjectNode;

/**
 * API-key authentication, service-level access control, caching and revocation through real HTTP requests to the
 * gateway, with real PostgreSQL and Redis (Phase 7). Configuration is written to the database and announced on
 * Redis exactly as admin-service does it.
 */
@ExtendWith(OutputCaptureExtension.class)
class GatewayAuthenticationIT extends GatewayIntegrationTestSupport {

    /** Comfortably below the 5 s test cache TTL: a change seen this fast was applied by an event or the poll. */
    private static final Duration EVENT_BOUND = Duration.ofSeconds(2);
    private static final Duration TTL = Duration.parse("PT" + TEST_CACHE_TTL.toUpperCase());

    private UUID clientId;
    private IssuedKey key;

    @BeforeEach
    void ordersAndBillingServicesAndAClientGrantedOrdersOnly() {
        STUB.reset();
        givenRoutes(route("orders", "/api/orders", STUB.baseUrl()).strip(2),
                route("billing", "/api/billing", STUB.baseUrl()).strip(2));
        clientId = insertClient("auth-it");
        key = issueKey(clientId);
        grant(clientId, "orders");
        // Every test calls from 127.0.0.1; start each with a clean failed-attempt count.
        redis.delete(AuthFailureThrottle.KEY_PREFIX + "127.0.0.1").block(Duration.ofSeconds(5));
    }

    private WebTestClient.ResponseSpec get(String apiKey, String path) {
        return clientWithKey(apiKey).get().uri(path).exchange();
    }

    /** The Problem Details body without the per-request id, for comparing responses. */
    private String withoutRequestId(EntityExchangeResult<byte[]> result) {
        ObjectNode body = (ObjectNode) json.readTree(new String(result.getResponseBodyContent(),
                StandardCharsets.UTF_8));
        assertThat(body.get("requestId").asString()).isNotBlank();
        body.remove("requestId");
        return body.toString();
    }

    private EntityExchangeResult<byte[]> unauthorized(WebTestClient.ResponseSpec response) {
        return response.expectStatus().isUnauthorized()
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals("WWW-Authenticate", "ApiKey realm=\"api-gateway\", header=\"X-API-Key\"")
                .expectHeader().valueEquals("Cache-Control", "no-store")
                .expectBody().returnResult();
    }

    // ----- Authentication -----

    @Test
    void aValidKeyIsAcceptedAndOnlyTheTrustedClientIdReachesTheBackend(CapturedOutput output) {
        clientWithKey(key.value()).get().uri("/api/orders/echo/42")
                .header("X-Client-Id", "spoofed-1", "spoofed-2")
                .header("x-client-id", "spoofed-3")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.path").isEqualTo("/echo/42")
                .jsonPath("$.headers['x-client-id']").isEqualTo(clientId.toString())
                .jsonPath("$.headers['x-api-key']").doesNotExist();

        await().atMost(Duration.ofSeconds(5)).until(() -> output.getOut().lines().anyMatch(line ->
                line.contains("route=orders status=200 outcome=SUCCESS") && line.contains("client=" + clientId)));
    }

    @Test
    void withoutAKeyEveryPathGetsTheSame401AndNothingIsForwarded(CapturedOutput output) {
        String expected = withoutRequestId(unauthorized(anonymousClient().get().uri("/api/orders/echo").exchange()));

        // Route existence is not revealed: unknown paths get exactly the same answer.
        for (String path : List.of("/api/billing/echo", "/api/does-not-exist", "/")) {
            assertThat(withoutRequestId(unauthorized(anonymousClient().get().uri(path).exchange())))
                    .isEqualTo(expected);
        }
        // An identity header alone is not a credential.
        unauthorized(anonymousClient().get().uri("/api/orders/echo").header("X-Client-Id", clientId.toString())
                .exchange());

        assertThat(expected).contains("\"status\":401", "\"code\":\"UNAUTHORIZED\"");
        assertThat(STUB.totalHits()).isZero();
        await().atMost(Duration.ofSeconds(5)).until(() -> output.getOut().contains(
                "path=\"/api/orders/echo\" route=- status=401 outcome=AUTH_MISSING"));
    }

    @Test
    void malformedKeysAreRejectedWithoutALookup(CapturedOutput output) {
        String expected = withoutRequestId(unauthorized(anonymousClient().get().uri("/api/orders/echo").exchange()));
        long lookupsBefore = credentialCache.loadCount();

        for (String malformed : List.of("", "agw_short", key.value() + "x", "Bearer " + key.value(),
                key.value().toUpperCase(), key.value().replace('_', '-'))) {
            assertThat(withoutRequestId(unauthorized(get(malformed, "/api/orders/echo")))).isEqualTo(expected);
        }
        // The same valid key twice: ambiguous, so refused.
        assertThat(withoutRequestId(unauthorized(anonymousClient().get().uri("/api/orders/echo")
                .header("X-API-Key", key.value(), key.value()).exchange()))).isEqualTo(expected);
        // Keys are only accepted in the header.
        unauthorized(anonymousClient().get().uri("/api/orders/echo?api_key=" + key.value()).exchange());

        assertThat(credentialCache.loadCount()).isEqualTo(lookupsBefore);
        assertThat(STUB.totalHits()).isZero();
        assertThat(output.getOut()).doesNotContain(key.value());
    }

    @Test
    void unknownRevokedAndExpiredKeysGetTheSameResponseAsAMissingKey(CapturedOutput output) {
        String expected = withoutRequestId(unauthorized(anonymousClient().get().uri("/api/orders/echo").exchange()));
        IssuedKey revoked = issueKey(clientId);
        revokeKeyInDatabase(revoked.id());
        IssuedKey expired = issueKey(clientId, Instant.now().minus(Duration.ofMinutes(1)));
        String unknown = "agw_" + "Zm9yZ2VkLWtleS10aGF0LXdhcy1uZXZlci1pc3N1ZWQx".substring(0, 43);

        for (String invalid : List.of(unknown, revoked.value(), expired.value())) {
            assertThat(withoutRequestId(unauthorized(get(invalid, "/api/orders/echo")))).isEqualTo(expected);
        }
        IssuedKey expiresLater = issueKey(clientId, Instant.now().plus(Duration.ofHours(1)));
        get(expiresLater.value(), "/api/orders/echo").expectStatus().isOk();

        assertThat(STUB.hits("echo")).isEqualTo(1);
        await().atMost(Duration.ofSeconds(5)).until(() -> output.getOut().lines()
                .filter(line -> line.contains("status=401 outcome=AUTH_INVALID")).count() >= 3);
        assertThat(output.getOut()).contains("Revoked API key presented: apiKeyId=" + revoked.id())
                .contains("Expired API key presented: apiKeyId=" + expired.id());
    }

    @Test
    void aKeyThatExpiresWhileCachedIsRejectedFromThatMoment() {
        IssuedKey shortLived = issueKey(clientId, Instant.now().plus(Duration.ofSeconds(2)));
        get(shortLived.value(), "/api/orders/echo").expectStatus().isOk();

        // Still cached (TTL 5 s), but the expiry time is checked on every request.
        await().atMost(Duration.ofSeconds(4)).pollInterval(Duration.ofMillis(200)).untilAsserted(() ->
                get(shortLived.value(), "/api/orders/echo").expectStatus().isUnauthorized());
    }

    @Test
    void aSuspendedClientIsForbiddenWithAnyOfItsKeys() {
        IssuedKey secondKey = issueKey(clientId);
        setClientStatus(clientId, "SUSPENDED");

        for (IssuedKey suspendedKey : List.of(key, secondKey)) {
            get(suspendedKey.value(), "/api/orders/echo").expectStatus().isForbidden()
                    .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .expectBody().jsonPath("$.code").isEqualTo("CLIENT_SUSPENDED");
        }
        assertThat(STUB.totalHits()).isZero();
    }

    // ----- Service-level access control -----

    @Test
    void aClientCanOnlyCallTheServicesItWasGranted(CapturedOutput output) {
        get(key.value(), "/api/billing/echo").expectStatus().isForbidden()
                .expectBody()
                .jsonPath("$.code").isEqualTo("FORBIDDEN")
                .jsonPath("$.status").isEqualTo(403);
        assertThat(STUB.totalHits()).isZero();

        get(key.value(), "/api/orders/echo").expectStatus().isOk();
        await().atMost(Duration.ofSeconds(5)).until(() -> output.getOut().lines().anyMatch(line ->
                line.contains("route=billing status=403 outcome=FORBIDDEN_SERVICE")
                        && line.contains("client=" + clientId)));
    }

    @Test
    void anAuthenticatedClientGets404ForPathsWithoutARoute() {
        get(key.value(), "/api/unknown/thing").expectStatus().isNotFound()
                .expectBody().jsonPath("$.code").isEqualTo("ROUTE_NOT_FOUND");
    }

    @Test
    void aDisabledServiceIsRefusedEvenBeforeTheRouteTableIsReloaded() {
        get(key.value(), "/api/orders/echo").expectStatus().isOk();

        setServiceEnabled("orders", false);
        // Only the grants are re-read here: the route is still in the table (no ROUTES_CHANGED, timer 1 h).
        publish(ConfigChangeType.ACCESS_CHANGED, clientId, null, null, null);
        await().atMost(EVENT_BOUND).untilAsserted(() ->
                get(key.value(), "/api/orders/echo").expectStatus().isForbidden());
        assertThat(currentRouteIds()).contains("orders");

        publish(ConfigChangeType.ROUTES_CHANGED, null, serviceId("orders"), null, null);
        await().atMost(EVENT_BOUND).untilAsserted(() ->
                get(key.value(), "/api/orders/echo").expectStatus().isNotFound());
    }

    // ----- Caching and revocation -----

    @Test
    void aRevocationEventIsAppliedImmediatelyAlthoughTheKeyIsCached() {
        get(key.value(), "/api/orders/echo").expectStatus().isOk();

        revokeKeyInDatabase(key.id());
        // Without an event the cached credential is still used (bounded by the TTL)...
        get(key.value(), "/api/orders/echo").expectStatus().isOk();

        // ...and the event evicts it at once.
        long start = System.nanoTime();
        publish(ConfigChangeType.API_KEY_REVOKED, clientId, null, key.id(), key.hash());
        await().atMost(EVENT_BOUND).pollInterval(Duration.ofMillis(20)).untilAsserted(() ->
                get(key.value(), "/api/orders/echo").expectStatus().isUnauthorized());
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(TTL);
    }

    @Test
    void suspensionAndReactivationApplyThroughClientChangedEvents() {
        get(key.value(), "/api/orders/echo").expectStatus().isOk();

        setClientStatus(clientId, "SUSPENDED");
        publish(ConfigChangeType.CLIENT_CHANGED, clientId, null, null, null);
        await().atMost(EVENT_BOUND).untilAsserted(() ->
                get(key.value(), "/api/orders/echo").expectStatus().isForbidden());

        setClientStatus(clientId, "ACTIVE");
        publish(ConfigChangeType.CLIENT_CHANGED, clientId, null, null, null);
        await().atMost(EVENT_BOUND).untilAsserted(() ->
                get(key.value(), "/api/orders/echo").expectStatus().isOk());
    }

    @Test
    void grantRevocationAndRegrantApplyThroughAccessChangedEvents() {
        get(key.value(), "/api/orders/echo").expectStatus().isOk();
        UUID orders = serviceId("orders");

        revokeGrant(clientId, "orders");
        publish(ConfigChangeType.ACCESS_CHANGED, clientId, orders, null, null);
        await().atMost(EVENT_BOUND).untilAsserted(() ->
                get(key.value(), "/api/orders/echo").expectStatus().isForbidden());

        grant(clientId, "orders");
        publish(ConfigChangeType.ACCESS_CHANGED, clientId, orders, null, null);
        await().atMost(EVENT_BOUND).untilAsserted(() ->
                get(key.value(), "/api/orders/echo").expectStatus().isOk());
    }

    @Test
    void aLostEventIsDetectedByTheVersionPoll(CapturedOutput output) {
        get(key.value(), "/api/orders/echo").expectStatus().isOk();

        revokeKeyInDatabase(key.id());
        bumpVersionWithoutEvent();

        long start = System.nanoTime();
        await().atMost(EVENT_BOUND).pollInterval(Duration.ofMillis(50)).untilAsserted(() ->
                get(key.value(), "/api/orders/echo").expectStatus().isUnauthorized());
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(TTL);
        assertThat(output.getOut()).contains("was reached without its event");
    }

    @Test
    void concurrentFirstRequestsShareOneCredentialAndOneGrantLookup() {
        evictAuthCaches();
        long credentialLookups = credentialCache.loadCount();
        long grantLookups = accessGrantCache.loadCount();
        WebClient web = WebClient.builder().baseUrl(gatewayUrl()).defaultHeader("X-API-Key", key.value()).build();

        List<Integer> statuses = Flux.range(0, 40)
                .flatMap(i -> web.get().uri("/api/orders/echo/" + i)
                        .exchangeToMono(response -> response.releaseBody().thenReturn(response.statusCode().value())),
                        40)
                .collectList()
                .block(Duration.ofSeconds(30));

        assertThat(statuses).hasSize(40).containsOnly(200);
        assertThat(credentialCache.loadCount() - credentialLookups).isEqualTo(1);
        assertThat(accessGrantCache.loadCount() - grantLookups).isEqualTo(1);
    }

    @Test
    void noRequestStartedAfterARevocationIsAppliedSucceeds() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder(URI.create(gatewayUrl() + "/api/orders/echo"))
                .header("X-API-Key", key.value()).GET().build();
        record Outcome(long startedAt, int status) {
        }
        List<Outcome> outcomes = new CopyOnWriteArrayList<>();
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong appliedAt = new AtomicLong(Long.MAX_VALUE);
        List<Thread> workers = IntStream.range(0, 8).mapToObj(i -> Thread.ofVirtual().start(() -> {
            while (running.get()) {
                long startedAt = System.nanoTime();
                try {
                    outcomes.add(new Outcome(startedAt,
                            http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()));
                } catch (Exception ex) {
                    outcomes.add(new Outcome(startedAt, -1));
                }
                // Paced, so the failed attempts after the revocation stay far below the throttle limit.
                sleep(10);
            }
        })).toList();

        await().atMost(Duration.ofSeconds(5)).until(() -> outcomes.stream().filter(o -> o.status() == 200).count() > 20);
        revokeKeyInDatabase(key.id());
        publish(ConfigChangeType.API_KEY_REVOKED, clientId, null, key.id(), key.hash());
        await().atMost(EVENT_BOUND).until(() -> {
            if (http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 401) {
                appliedAt.compareAndSet(Long.MAX_VALUE, System.nanoTime());
                return true;
            }
            return false;
        });
        Thread.sleep(500);
        running.set(false);
        for (Thread worker : workers) {
            worker.join(Duration.ofSeconds(10));
        }

        assertThat(outcomes).extracting(Outcome::status).containsOnly(200, 401);
        assertThat(outcomes).filteredOn(o -> o.startedAt() > appliedAt.get()).isNotEmpty()
                .extracting(Outcome::status).containsOnly(401);
    }

    // ----- Outages -----

    @Test
    void withRedisUnavailableKeysAreStillCheckedAndRevocationsApplyWithinTheCacheTtl() {
        IssuedKey warm = issueKey(clientId);
        get(warm.value(), "/api/orders/echo").expectStatus().isOk();
        try {
            pause(REDIS);

            // A key that is not cached yet: the throttle check times out (fails open) and PostgreSQL is asked.
            long start = System.nanoTime();
            get(key.value(), "/api/orders/echo").expectStatus().isOk();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
            get("agw_" + "B".repeat(43), "/api/orders/echo").expectStatus().isUnauthorized();

            // No event can be delivered now; the revocation applies when the cached entry expires.
            revokeKeyInDatabase(warm.id());
            await().atMost(TTL.plusSeconds(3)).pollInterval(Duration.ofMillis(250)).untilAsserted(() ->
                    get(warm.value(), "/api/orders/echo").expectStatus().isUnauthorized());
        } finally {
            unpause(REDIS);
        }

        // Events work again after Redis is back.
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            IssuedKey afterOutage = issueKey(clientId);
            get(afterOutage.value(), "/api/orders/echo").expectStatus().isOk();
            revokeKeyInDatabase(afterOutage.id());
            publish(ConfigChangeType.API_KEY_REVOKED, clientId, null, afterOutage.id(), afterOutage.hash());
            await().atMost(EVENT_BOUND).untilAsserted(() ->
                    get(afterOutage.value(), "/api/orders/echo").expectStatus().isUnauthorized());
        });
    }

    @Test
    void withPostgresUnavailableUncachedKeysFailClosedAndCachedKeysKeepWorking() {
        get(key.value(), "/api/orders/echo").expectStatus().isOk();
        IssuedKey notYetCached = issueKey(clientId);
        try {
            pause(POSTGRES);

            get(key.value(), "/api/orders/echo").expectStatus().isOk();
            get(notYetCached.value(), "/api/orders/echo")
                    .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                    .expectBody().jsonPath("$.code").isEqualTo("AUTH_UNAVAILABLE");
        } finally {
            unpause(POSTGRES);
        }
        // The failure was not cached.
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                get(notYetCached.value(), "/api/orders/echo").expectStatus().isOk());
    }

    // ----- Secrets -----

    @Test
    void keysAndKeyHashesNeverAppearInLogsOrResponses(CapturedOutput output) {
        IssuedKey revoked = issueKey(clientId);
        revokeKeyInDatabase(revoked.id());
        String unknown = "agw_" + "C".repeat(43);
        List<String> bodies = new CopyOnWriteArrayList<>();
        for (String apiKey : List.of(key.value(), revoked.value(), unknown)) {
            for (String path : List.of("/api/orders/echo", "/api/billing/echo", "/api/none")) {
                bodies.add(new String(get(apiKey, path).expectBody().returnResult().getResponseBodyContent(),
                        StandardCharsets.UTF_8));
            }
        }

        for (String secret : List.of(key.value(), key.hash(), revoked.value(), revoked.hash(), unknown,
                HASHER.hash(unknown), TEST_PEPPER)) {
            assertThat(output.getAll()).doesNotContain(secret);
            assertThat(bodies).noneMatch(body -> body.contains(secret));
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void pause(GenericContainer<?> container) {
        container.getDockerClient().pauseContainerCmd(container.getContainerId()).exec();
    }

    private static void unpause(GenericContainer<?> container) {
        container.getDockerClient().unpauseContainerCmd(container.getContainerId()).exec();
    }
}
