package com.richasingh.apigateway.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.common.model.RateLimitFailMode;
import com.richasingh.apigateway.gateway.clientcontext.ClientPrincipal;
import com.richasingh.apigateway.gateway.observability.GatewayMetrics;
import com.richasingh.apigateway.gateway.routing.BackendRouteFactory;
import com.richasingh.apigateway.gateway.web.GatewayError;
import com.richasingh.apigateway.gateway.web.GatewayRejectionException;
import com.richasingh.apigateway.gateway.web.RequestContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** How the filter turns policies and bucket decisions into forwarded requests, 429s and fail-mode behaviour. */
class RateLimitGlobalFilterTest {

    private final UUID clientId = UUID.randomUUID();
    private final UUID serviceId = UUID.randomUUID();
    private final UUID policyId = UUID.randomUUID();
    private final RateLimitPolicyStore store = mock(RateLimitPolicyStore.class);
    private final TokenBucketRateLimiter limiter = mock(TokenBucketRateLimiter.class);
    private final AtomicBoolean forwarded = new AtomicBoolean();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final GatewayFilterChain chain = exchange -> {
        forwarded.set(true);
        return exchange.getResponse().setComplete();
    };

    private RateLimitGlobalFilter filter(boolean enabled) {
        RateLimitProperties defaults = RateLimitSettingsTest.defaults();
        RateLimitProperties properties = new RateLimitProperties(enabled, defaults.redisTimeout(),
                defaults.policyRefreshInterval(), defaults.policyLoadTimeout(), Duration.ofSeconds(7),
                defaults.defaultPolicy(), defaults.circuitBreaker());
        return new RateLimitGlobalFilter(store, limiter, properties, new GatewayMetrics(registry));
    }

    /** {@code gateway.ratelimit.decisions} with the given labels (0 if never recorded). */
    private double decisions(String outcome, String scope) {
        Counter counter = registry.find(GatewayMetrics.RATE_LIMIT_DECISIONS).tags("outcome", outcome, "scope", scope)
                .counter();
        return counter == null ? 0 : counter.count();
    }

    private double allDecisions() {
        return registry.find(GatewayMetrics.RATE_LIMIT_DECISIONS).counters().stream().mapToDouble(Counter::count)
                .sum();
    }

    private void withClientPolicy() {
        when(store.current()).thenReturn(Optional.of(RateLimitPolicies.of(
                List.of(new RateLimitPolicyRecord(policyId, clientId, null, 3, 1, 60)),
                new RateLimitProperties.DefaultPolicy(false, 1, 1, 1))));
    }

    private MockServerWebExchange exchange(String failMode, boolean authenticated) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/orders"));
        Route.AsyncBuilder route = Route.async().id("orders").uri(URI.create("http://backend.example"))
                .predicate(ignored -> true)
                .metadata(BackendRouteFactory.SERVICE_ID_METADATA, serviceId.toString());
        if (failMode != null) {
            route.metadata(BackendRouteFactory.RATE_LIMIT_FAIL_MODE_METADATA, failMode);
        }
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR, route.build());
        if (authenticated) {
            RequestContext.recordClient(exchange, new ClientPrincipal(clientId, UUID.randomUUID()));
        }
        return exchange;
    }

    private GatewayRejectionException rejection(Mono<Void> result) {
        GatewayRejectionException[] caught = new GatewayRejectionException[1];
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> caught[0] = (GatewayRejectionException) error)
                .verify(Duration.ofSeconds(5));
        assertThat(forwarded).isFalse();
        return caught[0];
    }

    @Test
    void anAllowedRequestIsForwardedWithRateLimitHeaders() {
        withClientPolicy();
        when(limiter.tryConsume(anyString(), any()))
                .thenReturn(Mono.just(new RateLimitDecision(true, 3, 2, 0, 60_000)));
        MockServerWebExchange exchange = exchange("OPEN", true);

        StepVerifier.create(filter(true).filter(exchange, chain)).verifyComplete();

        assertThat(forwarded).isTrue();
        assertThat(exchange.getResponse().getHeaders().getFirst("X-RateLimit-Limit")).isEqualTo("3");
        assertThat(exchange.getResponse().getHeaders().getFirst("X-RateLimit-Remaining")).isEqualTo("2");
        assertThat(exchange.getResponse().getHeaders().getFirst("X-RateLimit-Reset")).isEqualTo("60");
        assertThat(RequestContext.rateLimitDegraded(exchange)).isFalse();
        assertThat(decisions("ALLOWED", "CLIENT")).isEqualTo(1);
        assertThat(allDecisions()).isEqualTo(1);
    }

    @Test
    void anEmptyBucketGives429WithRetryAfterAndHeaders() {
        withClientPolicy();
        when(limiter.tryConsume(anyString(), any()))
                .thenReturn(Mono.just(new RateLimitDecision(false, 3, 0, 20_000, 60_000)));

        GatewayRejectionException rejection = rejection(filter(true).filter(exchange("OPEN", true), chain));

        assertThat(rejection.error()).isEqualTo(GatewayError.RATE_LIMITED);
        assertThat(rejection.retryAfter()).contains(Duration.ofSeconds(20));
        assertThat(rejection.headers()).containsEntry("X-RateLimit-Limit", "3")
                .containsEntry("X-RateLimit-Remaining", "0").containsEntry("X-RateLimit-Reset", "60");
        assertThat(decisions("REJECTED", "CLIENT")).isEqualTo(1);
        assertThat(allDecisions()).isEqualTo(1);
    }

    @Test
    void redisUnavailableOnAFailOpenServiceForwardsWithoutHeadersAndMarksTheRequest() {
        withClientPolicy();
        when(limiter.tryConsume(anyString(), any()))
                .thenReturn(Mono.error(new RateLimitUnavailableException(new IllegalStateException())));
        MockServerWebExchange exchange = exchange("OPEN", true);

        StepVerifier.create(filter(true).filter(exchange, chain)).verifyComplete();

        assertThat(forwarded).isTrue();
        assertThat(RequestContext.rateLimitDegraded(exchange)).isTrue();
        assertThat(exchange.getResponse().getHeaders().containsHeader("X-RateLimit-Remaining")).isFalse();
        assertThat(decisions("FAIL_OPEN", "CLIENT")).isEqualTo(1);
        assertThat(allDecisions()).isEqualTo(1);
    }

    @Test
    void redisUnavailableOnAFailClosedServiceGives503() {
        withClientPolicy();
        when(limiter.tryConsume(anyString(), any()))
                .thenReturn(Mono.error(new RateLimitUnavailableException(new IllegalStateException())));

        GatewayRejectionException rejection = rejection(filter(true).filter(exchange("CLOSED", true), chain));

        assertThat(rejection.error()).isEqualTo(GatewayError.RATE_LIMIT_UNAVAILABLE);
        assertThat(rejection.retryAfter()).contains(Duration.ofSeconds(7));
        assertThat(decisions("FAIL_CLOSED", "CLIENT")).isEqualTo(1);
        assertThat(allDecisions()).isEqualTo(1);
    }

    @Test
    void policiesNotLoadedYetApplyTheFailMode() {
        when(store.current()).thenReturn(Optional.empty());

        assertThat(rejection(filter(true).filter(exchange("CLOSED", true), chain)).error())
                .isEqualTo(GatewayError.RATE_LIMIT_UNAVAILABLE);
        MockServerWebExchange open = exchange("OPEN", true);
        StepVerifier.create(filter(true).filter(open, chain)).verifyComplete();
        assertThat(RequestContext.rateLimitDegraded(open)).isTrue();
        verifyNoInteractions(limiter);
        // No policy could be resolved yet, so there is no scope.
        assertThat(decisions("FAIL_CLOSED", "none")).isEqualTo(1);
        assertThat(decisions("FAIL_OPEN", "none")).isEqualTo(1);
        assertThat(allDecisions()).isEqualTo(2);
    }

    @Test
    void aRequestWithoutAMatchingPolicyIsNotLimitedAndRedisIsNotCalled() {
        when(store.current()).thenReturn(Optional.of(RateLimitPolicies.of(List.of(),
                new RateLimitProperties.DefaultPolicy(false, 1, 1, 1))));

        StepVerifier.create(filter(true).filter(exchange("CLOSED", true), chain)).verifyComplete();

        assertThat(forwarded).isTrue();
        verifyNoInteractions(limiter);
        assertThat(decisions("NO_POLICY", "none")).isEqualTo(1);
        assertThat(allDecisions()).isEqualTo(1);
    }

    @Test
    void anUnauthenticatedRequestNeverReachesABucket() {
        withClientPolicy();

        assertThat(rejection(filter(true).filter(exchange("OPEN", false), chain)).error())
                .isEqualTo(GatewayError.AUTH_MISSING);
        verifyNoInteractions(limiter);
        assertThat(allDecisions()).isZero();
    }

    @Test
    void aBackendFailureAfterAnAllowedRequestIsNotMistakenForARedisFailure() {
        withClientPolicy();
        when(limiter.tryConsume(anyString(), any()))
                .thenReturn(Mono.just(new RateLimitDecision(true, 3, 2, 0, 60_000)));
        IllegalStateException backendFailure = new IllegalStateException("backend");
        GatewayFilterChain failing = exchange -> Mono.error(backendFailure);
        MockServerWebExchange exchange = exchange("OPEN", true);

        StepVerifier.create(filter(true).filter(exchange, failing)).expectErrorMatches(e -> e == backendFailure)
                .verify(Duration.ofSeconds(5));
        assertThat(RequestContext.rateLimitDegraded(exchange)).isFalse();
    }

    @Test
    void disabledRateLimitingForwardsEverything() {
        StepVerifier.create(filter(false).filter(exchange("CLOSED", true), chain)).verifyComplete();

        assertThat(forwarded).isTrue();
        verifyNoInteractions(limiter, store);
        assertThat(allDecisions()).isZero();
    }

    @Test
    void aRouteWithoutAValidFailModeFailsClosed() {
        assertThat(RateLimitGlobalFilter.failModeOf(null)).isEqualTo(RateLimitFailMode.CLOSED);
        Route bad = Route.async().id("x").uri(URI.create("http://backend.example")).predicate(ignored -> true)
                .metadata(BackendRouteFactory.RATE_LIMIT_FAIL_MODE_METADATA, "SOMETIMES").build();
        assertThat(RateLimitGlobalFilter.failModeOf(bad)).isEqualTo(RateLimitFailMode.CLOSED);
        Route open = Route.async().id("y").uri(URI.create("http://backend.example")).predicate(ignored -> true)
                .metadata(BackendRouteFactory.RATE_LIMIT_FAIL_MODE_METADATA, "OPEN").build();
        assertThat(RateLimitGlobalFilter.failModeOf(open)).isEqualTo(RateLimitFailMode.OPEN);
    }
}
