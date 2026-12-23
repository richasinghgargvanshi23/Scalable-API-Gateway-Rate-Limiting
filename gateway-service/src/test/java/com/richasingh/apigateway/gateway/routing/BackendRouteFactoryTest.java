package com.richasingh.apigateway.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.common.model.RateLimitFailMode;
import com.richasingh.apigateway.common.ssrf.SsrfSettings;
import com.richasingh.apigateway.common.ssrf.UrlSafetyPolicy;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.webflux.autoconfigure.WebFluxProperties;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.OrderedGatewayFilter;
import org.springframework.cloud.gateway.filter.factory.RetryGatewayFilterFactory;
import org.springframework.cloud.gateway.filter.factory.SpringCloudCircuitBreakerFilterFactory;
import org.springframework.cloud.gateway.filter.factory.StripPrefixGatewayFilterFactory;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.RouteMetadataUtils;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

class BackendRouteFactoryTest {

    private static final UrlSafetyPolicy POLICY = new UrlSafetyPolicy(
            new SsrfSettings(true, Set.of(80, 8080, 443), List.of()), host -> {
                throw new AssertionError("Route loading must not resolve host names");
            });

    @SuppressWarnings("unchecked")
    private final ObjectProvider<SpringCloudCircuitBreakerFilterFactory> noCircuitBreaker = mock(ObjectProvider.class);

    private BackendRouteFactory factory(boolean circuitBreakerEnabled, int retries) {
        GatewayResilienceProperties resilience = new GatewayResilienceProperties(
                new GatewayResilienceProperties.CircuitBreaker(circuitBreakerEnabled, 50, 20, 10, Duration.ofSeconds(30), 3),
                new GatewayResilienceProperties.Retry(retries, Duration.ofMillis(50), Duration.ofMillis(500)));
        when(noCircuitBreaker.getIfAvailable()).thenReturn(null);
        return new BackendRouteFactory(POLICY, new PathRoutePredicateFactory(new WebFluxProperties()),
                new StripPrefixGatewayFilterFactory(), new RetryGatewayFilterFactory(), noCircuitBreaker, resilience);
    }

    private static BackendServiceDefinition service(String prefix, String target, int strip, boolean retry) {
        return new BackendServiceDefinition(UUID.randomUUID(), "orders", prefix, target, strip, 1500, 4000, retry,
                RateLimitFailMode.OPEN);
    }

    private static boolean matches(Route route, String path) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get(path));
        return Boolean.TRUE.equals(Mono.from(route.getPredicate().apply(exchange)).block());
    }

    @Test
    void routeMatchesThePrefixAndEverythingBelowItSegmentBySegment() {
        Route route = factory(false, 1).toRoute(service("/api/orders", "http://orders.internal:8080", 0, false))
                .orElseThrow();

        assertThat(matches(route, "/api/orders")).isTrue();
        assertThat(matches(route, "/api/orders/")).isTrue();
        assertThat(matches(route, "/api/orders/42")).isTrue();
        assertThat(matches(route, "/api/orders/42/items")).isTrue();
        assertThat(matches(route, "/api/ordersx")).isFalse();
        assertThat(matches(route, "/api/orders-admin/1")).isFalse();
        assertThat(matches(route, "/api")).isFalse();
        assertThat(matches(route, "/other/api/orders")).isFalse();
    }

    @Test
    void routeCarriesTargetTimeoutsServiceIdAndOrder() {
        BackendServiceDefinition service = service("/api/orders", "http://orders.internal:8080", 0, false);

        Route route = factory(false, 1).toRoute(service).orElseThrow();

        assertThat(route.getId()).isEqualTo("orders");
        assertThat(route.getUri().toString()).isEqualTo("http://orders.internal:8080");
        assertThat(route.getMetadata()).containsEntry(RouteMetadataUtils.CONNECT_TIMEOUT_ATTR, 1500)
                .containsEntry(RouteMetadataUtils.RESPONSE_TIMEOUT_ATTR, 4000L)
                .containsEntry(BackendRouteFactory.SERVICE_ID_METADATA, service.serviceId().toString());
        assertThat(route.getOrder()).isEqualTo(-"/api/orders".length());
        assertThat(route.getFilters()).isEmpty();
    }

    @Test
    void longerPrefixesAreOrderedFirst() {
        BackendRouteFactory factory = factory(false, 1);
        Route general = factory.toRoute(service("/api", "http://a.internal", 0, false)).orElseThrow();
        Route specific = factory.toRoute(service("/api/orders", "http://b.internal", 0, false)).orElseThrow();

        assertThat(specific.getOrder()).isLessThan(general.getOrder());
    }

    @Test
    void stripPrefixAndRetryBecomeOrderedFilters() {
        Route route = factory(false, 1).toRoute(service("/api/orders", "http://orders.internal", 2, true))
                .orElseThrow();

        List<GatewayFilter> filters = route.getFilters();
        assertThat(filters).hasSize(2).allSatisfy(filter -> assertThat(filter).isInstanceOf(OrderedGatewayFilter.class));
        assertThat(((OrderedGatewayFilter) filters.get(0)).getOrder()).isEqualTo(1);
        assertThat(((OrderedGatewayFilter) filters.get(1)).getOrder()).isEqualTo(2);
        assertThat(filters.get(0).toString()).contains("Retry");
        assertThat(filters.get(1).toString()).contains("StripPrefix");
    }

    @Test
    void retryIsOmittedWhenDisabledForTheServiceOrGlobally() {
        assertThat(factory(false, 1).toRoute(service("/api/orders", "http://orders.internal", 0, false))
                .orElseThrow().getFilters()).isEmpty();
        assertThat(factory(false, 0).toRoute(service("/api/orders", "http://orders.internal", 0, true))
                .orElseThrow().getFilters()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://169.254.169.254", "http://127.0.0.1:8080", "http://localhost:8080",
            "http://10.0.0.5", "http://metadata.google.internal", "https://orders.internal/path",
            "https://orders.internal:22", "ftp://orders.internal", "not a url"})
    void unsafeTargetsAreSkipped(String target) {
        assertThat(factory(false, 1).toRoute(service("/api/orders", target, 0, false))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator", "/actuator/health", "/actuator/x/y"})
    void prefixesReservedForTheGatewayAreSkipped(String prefix) {
        assertThat(factory(false, 1).toRoute(service(prefix, "http://orders.internal", 0, false))).isEmpty();
    }

    @Test
    void aSimilarButUnreservedPrefixIsAllowed() {
        assertThat(factory(false, 1).toRoute(service("/actuators", "http://orders.internal", 0, false))).isPresent();
    }
}
