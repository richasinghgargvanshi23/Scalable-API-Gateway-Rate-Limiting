package com.richasingh.apigateway.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.richasingh.apigateway.common.event.ConfigChangeType;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4JCircuitBreakerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Gateway routing, resilience and connection-time SSRF protection against real HTTP backends (Phase 6). Requires
 * Docker for PostgreSQL and Redis.
 */
@ExtendWith(OutputCaptureExtension.class)
class GatewayRoutingIT extends GatewayIntegrationTestSupport {

    @Autowired
    private ReactiveResilience4JCircuitBreakerFactory circuitBreakers;

    @BeforeEach
    void resetStubs() {
        STUB.reset();
        OTHER_STUB.reset();
    }

    // ----- Routing: path, query, headers, methods, bodies -----

    @Test
    void forwardsPathQueryAndHeadersAndStripsGatewayOnlyHeaders() {
        givenRoutes(route("stub", "/api/stub", STUB.baseUrl()).strip(2));
        String requestId = UUID.randomUUID().toString();

        client().get().uri(URI.create(gatewayUrl() + "/api/stub/echo/items/42?a=1&b=two%20words&a=3"))
                .header("X-Custom", "custom-value")
                .header("X-Client-Id", "spoofed-client")
                .header("X-Request-Id", requestId)
                .header("Authorization", "Bearer backend-token")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Request-Id", requestId)
                .expectBody()
                .jsonPath("$.method").isEqualTo("GET")
                .jsonPath("$.path").isEqualTo("/echo/items/42")
                .jsonPath("$.query").isEqualTo("a=1&b=two%20words&a=3")
                .jsonPath("$.headers['x-custom']").isEqualTo("custom-value")
                .jsonPath("$.headers['authorization']").isEqualTo("Bearer backend-token")
                .jsonPath("$.headers['x-request-id']").isEqualTo(requestId)
                .jsonPath("$.headers['x-api-key']").doesNotExist()
                // Replaced by the id of the client the gateway authenticated.
                .jsonPath("$.headers['x-client-id']").isEqualTo(ROUTING_CLIENT_ID.toString());

        client().get().uri(URI.create(gatewayUrl() + "/api/stub/echo/a%20b/c%2Bd?q=%26x%3D1"))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.path").isEqualTo("/echo/a%20b/c%2Bd")
                .jsonPath("$.query").isEqualTo("q=%26x%3D1");
    }

    @Test
    void forwardsEveryMethodWithItsBodyAndContentType() {
        givenRoutes(route("methods", "/api/methods", STUB.baseUrl()).strip(2));

        for (HttpMethod method : List.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE)) {
            client().method(method).uri("/api/methods/echo")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{\"method\":\"" + method.name() + "\"}")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.method").isEqualTo(method.name())
                    .jsonPath("$.body").isEqualTo("{\"method\":\"" + method.name() + "\"}")
                    .jsonPath("$.headers['content-type']").isEqualTo("application/json");
        }
        client().head().uri("/api/methods/echo").exchange().expectStatus().isOk();
        assertThat(STUB.hits("echo")).isEqualTo(5);
    }

    @Test
    void largeBodiesAreStreamedThroughUnchanged() {
        givenRoutes(route("large", "/api/large", STUB.baseUrl()).strip(2));
        // Larger than typical network buffers; the test client itself buffers at most 256 KiB of response.
        String body = "x".repeat(200 * 1024);

        client().post().uri("/api/large/echo").contentType(MediaType.TEXT_PLAIN).bodyValue(body)
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.body").isEqualTo(body);
    }

    @Test
    void withoutStripPrefixTheFullPathIsForwarded() {
        givenRoutes(route("echo-root", "/echo", STUB.baseUrl()));

        client().get().uri("/echo/nested/path").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.path").isEqualTo("/echo/nested/path");
    }

    @Test
    void theLongestMatchingPrefixWins() {
        givenRoutes(route("general", "/api/shop", STUB.baseUrl()).strip(2),
                route("specific", "/api/shop/special", OTHER_STUB.baseUrl()).strip(3));

        client().get().uri("/api/shop/special/echo").exchange().expectStatus().isOk();
        client().get().uri("/api/shop/echo").exchange().expectStatus().isOk();

        assertThat(OTHER_STUB.hits("echo")).isEqualTo(1);
        assertThat(STUB.hits("echo")).isEqualTo(1);
    }

    @Test
    void backendResponsesArePassedThroughUnchanged() {
        givenRoutes(route("statuses", "/api/statuses", STUB.baseUrl()).strip(2));

        client().get().uri("/api/statuses/status/201").exchange().expectStatus().isCreated()
                .expectBody().jsonPath("$.status").isEqualTo("201");
        // A backend 404 is the backend's answer, not ROUTE_NOT_FOUND.
        client().get().uri("/api/statuses/status/404").exchange().expectStatus().isNotFound()
                .expectHeader().contentType(MediaType.APPLICATION_JSON)
                .expectBody().jsonPath("$.status").isEqualTo("404");
        client().get().uri("/api/statuses/status/500").exchange().expectStatus().isEqualTo(500)
                .expectBody().jsonPath("$.status").isEqualTo("500");
    }

    // ----- Route exposure -----

    @Test
    void unknownPathsGetAProblemDetails404WithARequestId() {
        givenRoutes(route("stub", "/api/stub", STUB.baseUrl()).strip(2));

        EntityExchangeResult<byte[]> result = client().get().uri("/api/unknown/thing")
                .header("X-Request-Id", "not-a-uuid")
                .exchange()
                .expectStatus().isNotFound()
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectHeader().valueEquals("Cache-Control", "no-store")
                .expectBody()
                .jsonPath("$.status").isEqualTo(404)
                .jsonPath("$.code").isEqualTo("ROUTE_NOT_FOUND")
                .jsonPath("$.title").isEqualTo("Not Found")
                .returnResult();
        String requestId = result.getResponseHeaders().getFirst("X-Request-Id");
        assertThat(UUID.fromString(requestId).toString()).isEqualTo(requestId);
        assertThat(new String(result.getResponseBody(), StandardCharsets.UTF_8)).contains(requestId);
        assertThat(STUB.totalHits()).isZero();
    }

    @Test
    void aPrefixOnlyMatchesWholePathSegments() {
        givenRoutes(route("stub", "/api/stub", STUB.baseUrl()).strip(2));

        client().get().uri("/api/stubx/echo").exchange().expectStatus().isNotFound()
                .expectBody().jsonPath("$.code").isEqualTo("ROUTE_NOT_FOUND");
        client().get().uri("/api/stub-admin/echo").exchange().expectStatus().isNotFound();
        assertThat(STUB.totalHits()).isZero();
    }

    @Test
    void disabledServicesAreNotRouted() {
        givenRoutes(route("enabled", "/api/enabled", STUB.baseUrl()).strip(2),
                route("disabled", "/api/disabled", STUB.baseUrl()).strip(2).disabled());

        client().get().uri("/api/disabled/echo").exchange().expectStatus().isNotFound();
        client().get().uri("/api/enabled/echo").exchange().expectStatus().isOk();
        assertThat(STUB.hits("echo")).isEqualTo(1);
    }

    @Test
    void routeChangesApplyAfterARefresh() {
        givenRoutes(route("before", "/api/before", STUB.baseUrl()).strip(2));
        client().get().uri("/api/before/echo").exchange().expectStatus().isOk();

        givenRoutes(route("after", "/api/after", STUB.baseUrl()).strip(2));

        client().get().uri("/api/before/echo").exchange().expectStatus().isNotFound();
        client().get().uri("/api/after/echo").exchange().expectStatus().isOk();
    }

    @Test
    void aRoutesChangedEventOnRedisReloadsRoutesImmediately() {
        givenRoutes(route("pubsub-before", "/api/pubsub-before", STUB.baseUrl()).strip(2));
        // Written directly, as admin-service would; the periodic refresh is 1 h in these tests.
        writeRoutes(route("pubsub-after", "/api/pubsub-after", STUB.baseUrl()).strip(2));

        publish(ConfigChangeType.CLIENT_CHANGED, UUID.randomUUID(), null, null, null);
        await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3))
                .until(() -> currentRouteIds().equals(Set.of("pubsub-before")));

        publish(ConfigChangeType.ROUTES_CHANGED, null, null, null, null);
        await().atMost(Duration.ofSeconds(10))
                .until(() -> currentRouteIds().equals(Set.of("pubsub-after")));
        client().get().uri("/api/pubsub-after/echo").exchange().expectStatus().isOk();
    }

    @Test
    void everyRequestIsLoggedOnceIncludingClientAborts(CapturedOutput output) {
        givenRoutes(route("abort", "/api/abort", STUB.baseUrl()).strip(2).responseTimeout(10_000));
        String requestId = UUID.randomUUID().toString();

        // The client gives up long before the backend answers.
        WebClient.create(gatewayUrl()).get().uri("/api/abort/slow").header("X-Request-Id", requestId)
                .header("X-API-Key", ROUTING_KEY.value())
                .retrieve().toBodilessEntity()
                .timeout(Duration.ofMillis(300))
                .onErrorResume(ex -> Mono.empty())
                .block(Duration.ofSeconds(5));

        await().atMost(Duration.ofSeconds(5)).until(() -> output.getOut().contains(
                "route=abort status=499 outcome=CLIENT_ABORTED"));
        String line = output.getOut().lines().filter(l -> l.contains("requestId=" + requestId)).findFirst()
                .orElseThrow();
        assertThat(line).contains("method=GET path=\"/api/abort/slow\"");
        assertThat(output.getOut().lines().filter(l -> l.contains("requestId=" + requestId))).hasSize(1);
    }

    @Test
    void pathTraversalIsRejectedBeforeRouting() {
        givenRoutes(route("stub", "/api/stub", STUB.baseUrl()).strip(2));

        for (String path : List.of("/api/stub/%2e%2e/echo", "/api/stub/..%2fecho", "/api/stub/echo%2f..%2f..")) {
            client().get().uri(URI.create(gatewayUrl() + path)).exchange().expectStatus().isBadRequest();
        }
        assertThat(STUB.totalHits()).isZero();
    }

    @Test
    void noActuatorEndpointIsServedOnTheApiPort() {
        givenRoutes(route("stub", "/api/stub", STUB.baseUrl()).strip(2));

        // Phase 10: actuator lives only on the management port; here every actuator path is an unknown route.
        for (String path : List.of("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness",
                "/actuator", "/actuator/env", "/actuator/prometheus", "/actuator/info", "/actuator/beans")) {
            client().get().uri(path).exchange().expectStatus().isNotFound()
                    .expectBody().jsonPath("$.code").isEqualTo("ROUTE_NOT_FOUND");
        }
        client().post().uri("/actuator/health").exchange().expectStatus().isNotFound();
    }

    @Test
    void aBackendServiceCannotClaimAGatewayReservedPrefix() {
        givenRoutes(Set.of("stub"), route("stub", "/api/stub", STUB.baseUrl()).strip(2),
                route("hijack", "/actuator", STUB.baseUrl()));

        client().get().uri("/actuator/env").exchange().expectStatus().isNotFound();
        assertThat(STUB.totalHits()).isZero();
    }

    @Test
    void clientSuppliedForwardingHeadersAreNotTrusted() {
        givenRoutes(route("fwd", "/api/fwd", STUB.baseUrl()).strip(2));

        client().get().uri("/api/fwd/echo")
                .header("X-Forwarded-For", "203.0.113.66")
                .header("X-Forwarded-Host", "evil.example")
                .header("Forwarded", "for=203.0.113.66;host=evil.example")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.headers['x-forwarded-host']").doesNotExist()
                .jsonPath("$.headers['forwarded']").doesNotExist()
                .jsonPath("$.headers['x-forwarded-for']").doesNotExist();
    }

    // ----- Failures: unavailable, timeouts, isolation, retry, circuit breaker -----

    @Test
    void anUnreachableBackendGivesA503WithoutBackendDetails() {
        givenRoutes(route("down", "/api/down", "http://127.0.0.1:" + CLOSED_PORT));

        EntityExchangeResult<byte[]> result = client().get().uri("/api/down/anything").exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody().jsonPath("$.code").isEqualTo("UPSTREAM_UNAVAILABLE")
                .returnResult();
        assertNoBackendDetails(result, String.valueOf(CLOSED_PORT));
    }

    @Test
    void aConnectTimeoutGivesA503WithinTheConfiguredTime() {
        // TEST-NET-1 (RFC 5737) is not routed: the connection attempt hangs (or fails at once on some networks).
        givenRoutes(route("blackhole", "/api/blackhole", "http://192.0.2.1:80").connectTimeout(500));

        long start = System.nanoTime();
        client().get().uri("/api/blackhole/x").exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectBody().jsonPath("$.code").isEqualTo("UPSTREAM_UNAVAILABLE");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
    }

    @Test
    void aSlowBackendGivesA504AtTheRouteResponseTimeout() {
        givenRoutes(route("slow", "/api/slow", STUB.baseUrl()).strip(2).responseTimeout(400));

        long start = System.nanoTime();
        EntityExchangeResult<byte[]> result = client().get().uri("/api/slow/slow").exchange()
                .expectStatus().isEqualTo(HttpStatus.GATEWAY_TIMEOUT)
                .expectBody().jsonPath("$.code").isEqualTo("UPSTREAM_TIMEOUT")
                .returnResult();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(StubBackend.SLOW_MS));
        assertNoBackendDetails(result, String.valueOf(STUB.port()));
    }

    @Test
    void aSlowBackendDoesNotDelayRequestsToOtherRoutes() {
        givenRoutes(route("iso-slow", "/api/iso-slow", STUB.baseUrl()).strip(2).responseTimeout(2_500),
                route("iso-fast", "/api/iso-fast", OTHER_STUB.baseUrl()).strip(2));
        WebClient web = WebClient.builder().baseUrl(gatewayUrl())
                .defaultHeader("X-API-Key", ROUTING_KEY.value()).build();
        Mono<List<Integer>> slowCalls = Flux.merge(IntStream.range(0, 8)
                        .mapToObj(i -> web.get().uri("/api/iso-slow/slow")
                                .exchangeToMono(response -> response.releaseBody()
                                        .thenReturn(response.statusCode().value())))
                        .toList())
                .collectList()
                .cache();
        slowCalls.subscribe();
        await().atMost(Duration.ofSeconds(5)).until(() -> STUB.hits("slow") >= 8);

        for (int i = 0; i < 10; i++) {
            long start = System.nanoTime();
            client().get().uri("/api/iso-fast/echo").exchange().expectStatus().isOk();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
        }
        assertThat(slowCalls.block(Duration.ofSeconds(15))).hasSize(8).containsOnly(504);
    }

    @Test
    void idempotentRequestsAreRetriedOnceAfterA503ButOtherMethodsAreNot() {
        givenRoutes(route("retry", "/api/retry", STUB.baseUrl()).strip(2).retry(true));

        client().get().uri("/api/retry/flaky").exchange().expectStatus().isOk();
        assertThat(STUB.hits("flaky")).isEqualTo(2);

        STUB.reset();
        client().post().uri("/api/retry/flaky").exchange().expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(STUB.hits("flaky")).isEqualTo(1);
    }

    @Test
    void withoutRetryEnabledA503IsReturnedAfterOneAttempt() {
        givenRoutes(route("no-retry", "/api/no-retry", STUB.baseUrl()).strip(2).retry(false));

        client().get().uri("/api/no-retry/flaky").exchange().expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(STUB.hits("flaky")).isEqualTo(1);
    }

    @Test
    void repeatedConnectionFailuresOpenTheRouteCircuitWithoutAffectingOtherRoutes() {
        givenRoutes(route("cb-down", "/api/cb-down", "http://127.0.0.1:" + CLOSED_PORT),
                route("cb-healthy", "/api/cb-healthy", STUB.baseUrl()).strip(2));

        for (int i = 0; i < 4; i++) {
            client().get().uri("/api/cb-down/x").exchange().expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        }
        CircuitBreaker breaker = circuitBreakers.getCircuitBreakerRegistry().circuitBreaker("cb-down");
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);

        long notPermittedBefore = breaker.getMetrics().getNumberOfNotPermittedCalls();
        client().get().uri("/api/cb-down/x").exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectBody().jsonPath("$.code").isEqualTo("UPSTREAM_UNAVAILABLE");
        assertThat(breaker.getMetrics().getNumberOfNotPermittedCalls()).isEqualTo(notPermittedBefore + 1);

        client().get().uri("/api/cb-healthy/echo").exchange().expectStatus().isOk();
        assertThat(circuitBreakers.getCircuitBreakerRegistry().circuitBreaker("cb-healthy").getState())
                .isEqualTo(CircuitBreaker.State.CLOSED);
    }

    // ----- SSRF: route loading, connection time, DNS rebinding, redirects -----

    @Test
    void routesToBlockedTargetsAreNeverLoaded() {
        givenRoutes(Set.of("safe"), route("safe", "/api/safe", STUB.baseUrl()).strip(2),
                route("metadata", "/api/metadata", "http://169.254.169.254"),
                route("private", "/api/private", "http://10.0.0.5:8080"),
                route("zero", "/api/zero", "http://0.0.0.0:" + STUB.port()),
                route("bad-port", "/api/bad-port", "http://127.0.0.1:22"));

        for (String path : List.of("/api/metadata/latest", "/api/private/x", "/api/zero/echo", "/api/bad-port/x")) {
            client().get().uri(path).exchange().expectStatus().isNotFound();
        }
    }

    @Test
    void aHostNameResolvingToTheMetadataAddressIsBlockedAtConnectionTime() {
        DNS.answer("meta.test", List.of("169.254.169.254"));
        givenRoutes(route("meta", "/api/meta", "http://meta.test:" + STUB.port()));

        EntityExchangeResult<byte[]> result = client().get().uri("/api/meta/latest/meta-data").exchange()
                .expectStatus().isEqualTo(HttpStatus.BAD_GATEWAY)
                .expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody().jsonPath("$.code").isEqualTo("SSRF_BLOCKED")
                .returnResult();
        assertNoBackendDetails(result, "169.254");
        assertThat(new String(result.getResponseBody(), StandardCharsets.UTF_8)).doesNotContain("meta.test");
    }

    @Test
    void dnsRebindingAfterTheRouteWasAcceptedIsBlocked() {
        DNS.answer("rebind.test", List.of("127.0.0.1"), List.of("169.254.169.254"));
        givenRoutes(route("rebind", "/api/rebind", "http://rebind.test:" + STUB.port()).strip(2));

        // First connection: the name resolves to the (development-allowed) loopback backend.
        client().get().uri("/api/rebind/close").exchange().expectStatus().isOk();
        // The backend closed the connection, so the next request resolves again and gets the rebound answer.
        client().get().uri("/api/rebind/close").exchange()
                .expectStatus().isEqualTo(HttpStatus.BAD_GATEWAY)
                .expectBody().jsonPath("$.code").isEqualTo("SSRF_BLOCKED");

        assertThat(STUB.hits("close")).isEqualTo(1);
        assertThat(DNS.lookups("rebind.test")).isGreaterThanOrEqualTo(2);
    }

    @Test
    void aMultiAddressAnswerWithOnePrivateAddressIsBlocked() {
        DNS.answer("mixed.test", List.of("127.0.0.1", "10.0.0.1"));
        givenRoutes(route("mixed", "/api/mixed", "http://mixed.test:" + STUB.port()).strip(2));

        client().get().uri("/api/mixed/echo").exchange()
                .expectStatus().isEqualTo(HttpStatus.BAD_GATEWAY)
                .expectBody().jsonPath("$.code").isEqualTo("SSRF_BLOCKED");
        assertThat(STUB.totalHits()).isZero();
    }

    @Test
    void ssrfRefusalsDoNotOpenTheCircuit() {
        DNS.answer("meta2.test", List.of("169.254.169.254"));
        givenRoutes(route("meta2", "/api/meta2", "http://meta2.test:" + STUB.port()));

        for (int i = 0; i < 6; i++) {
            client().get().uri("/api/meta2/x").exchange().expectStatus().isEqualTo(HttpStatus.BAD_GATEWAY);
        }
        assertThat(circuitBreakers.getCircuitBreakerRegistry().circuitBreaker("meta2").getState())
                .isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void redirectsAreReturnedToTheClientAndNeverFollowedByTheGateway() {
        STUB.redirectTo(OTHER_STUB.baseUrl() + "/echo/internal");
        givenRoutes(route("redir", "/api/redir", STUB.baseUrl()).strip(2));

        client().get().uri("/api/redir/redirect").exchange()
                .expectStatus().isFound()
                .expectHeader().valueEquals("Location", OTHER_STUB.baseUrl() + "/echo/internal");
        assertThat(STUB.hits("redirect")).isEqualTo(1);
        assertThat(OTHER_STUB.totalHits()).isZero();

        STUB.redirectTo("http://169.254.169.254/latest/meta-data/");
        client().get().uri("/api/redir/redirect").exchange().expectStatus().isFound();
    }

    private static void assertNoBackendDetails(EntityExchangeResult<byte[]> result, String backendDetail) {
        String body = new String(result.getResponseBody(), StandardCharsets.UTF_8);
        assertThat(body)
                .doesNotContain(backendDetail)
                .doesNotContain("127.0.0.1")
                .doesNotContain("Exception")
                .doesNotContain("at org.")
                .doesNotContainIgnoringCase("connection refused");
    }
}
