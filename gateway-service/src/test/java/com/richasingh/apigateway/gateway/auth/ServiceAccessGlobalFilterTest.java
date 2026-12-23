package com.richasingh.apigateway.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.gateway.clientcontext.ClientPrincipal;
import com.richasingh.apigateway.gateway.routing.BackendRouteFactory;
import com.richasingh.apigateway.gateway.web.GatewayError;
import com.richasingh.apigateway.gateway.web.GatewayRejectionException;
import com.richasingh.apigateway.gateway.web.RequestContext;
import java.net.URI;
import java.time.Duration;
import java.util.Set;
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

/** Service-level access decisions, fail-closed behaviour and ordering of the access filter. */
class ServiceAccessGlobalFilterTest {

    private final AccessGrantCache grants = mock(AccessGrantCache.class);
    private final ServiceAccessGlobalFilter filter = new ServiceAccessGlobalFilter(grants);
    private final UUID clientId = UUID.randomUUID();
    private final UUID serviceId = UUID.randomUUID();
    private final AtomicBoolean forwarded = new AtomicBoolean();
    private final GatewayFilterChain chain = exchange -> {
        forwarded.set(true);
        return Mono.empty();
    };

    private MockServerWebExchange exchange(boolean authenticated, String serviceIdMetadata) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/orders"));
        Route.AsyncBuilder route = Route.async().id("orders").uri(URI.create("http://backend.example"))
                .predicate(ignored -> true);
        if (serviceIdMetadata != null) {
            route.metadata(BackendRouteFactory.SERVICE_ID_METADATA, serviceIdMetadata);
        }
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR, route.build());
        if (authenticated) {
            RequestContext.recordClient(exchange, new ClientPrincipal(clientId, UUID.randomUUID()));
        }
        return exchange;
    }

    private void refusedWith(Mono<Void> result, GatewayError expected) {
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOfSatisfying(GatewayRejectionException.class,
                                rejection -> assertThat(rejection.error()).isEqualTo(expected)))
                .verify(Duration.ofSeconds(5));
        assertThat(forwarded).isFalse();
    }

    @Test
    void aGrantedClientIsForwarded() {
        when(grants.callableServices(clientId)).thenReturn(Mono.just(Set.of(UUID.randomUUID(), serviceId)));

        StepVerifier.create(filter.filter(exchange(true, serviceId.toString()), chain)).verifyComplete();
        assertThat(forwarded).isTrue();
    }

    @Test
    void aClientWithoutAGrantIsRefused() {
        when(grants.callableServices(clientId)).thenReturn(Mono.just(Set.of(UUID.randomUUID())));

        refusedWith(filter.filter(exchange(true, serviceId.toString()), chain), GatewayError.FORBIDDEN_SERVICE);
    }

    @Test
    void anUnauthenticatedRequestIsRefusedEvenIfItReachedRouting() {
        refusedWith(filter.filter(exchange(false, serviceId.toString()), chain), GatewayError.AUTH_MISSING);
    }

    @Test
    void aRouteWithoutAValidServiceIdIsRefused() {
        refusedWith(filter.filter(exchange(true, null), chain), GatewayError.FORBIDDEN_SERVICE);
        refusedWith(filter.filter(exchange(true, "not-a-uuid"), chain), GatewayError.FORBIDDEN_SERVICE);
    }

    @Test
    void grantsThatCannotBeLoadedFailClosedWith503() {
        when(grants.callableServices(clientId)).thenReturn(Mono.error(new IllegalStateException("db down")));

        refusedWith(filter.filter(exchange(true, serviceId.toString()), chain), GatewayError.AUTH_UNAVAILABLE);
    }

    @Test
    void backendFailuresAfterTheCheckKeepTheirOwnClassification() {
        when(grants.callableServices(clientId)).thenReturn(Mono.just(Set.of(serviceId)));
        IllegalStateException backendFailure = new IllegalStateException("connection reset");

        StepVerifier.create(filter.filter(exchange(true, serviceId.toString()), exchange -> Mono.error(backendFailure)))
                .expectErrorMatches(error -> error == backendFailure)
                .verify(Duration.ofSeconds(5));
    }

    @Test
    void runsBeforeEveryRouteFilter() {
        // Route filters (circuit breaker, retry, strip prefix) are ordered 1, 2, 3, ...
        assertThat(filter.getOrder()).isLessThan(1);
    }
}
