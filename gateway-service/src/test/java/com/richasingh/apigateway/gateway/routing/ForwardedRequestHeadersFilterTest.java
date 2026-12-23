package com.richasingh.apigateway.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.richasingh.apigateway.gateway.clientcontext.ClientPrincipal;
import com.richasingh.apigateway.gateway.logging.RequestLogRecorder;
import com.richasingh.apigateway.gateway.observability.GatewayMetrics;
import com.richasingh.apigateway.gateway.web.RequestContext;
import com.richasingh.apigateway.gateway.web.RequestContextWebFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

class ForwardedRequestHeadersFilterTest {

    private final ForwardedRequestHeadersFilter filter = new ForwardedRequestHeadersFilter();

    @Test
    void removesGatewayCredentialsAndClientIdAndSetsTheRequestId() {
        UUID requestId = UUID.randomUUID();
        MockServerWebExchange original = MockServerWebExchange.from(MockServerHttpRequest.get("/api/orders")
                .header("X-API-Key", "agw_secret")
                .header("X-Client-Id", "spoofed")
                .header("X-Request-Id", requestId.toString())
                .header("Authorization", "Bearer backend-token")
                .header("X-Custom", "a", "b"));
        ServerWebExchange exchange = withRequestContext(original);

        HttpHeaders forwarded = filter.filter(exchange.getRequest().getHeaders(), exchange);

        assertThat(forwarded.containsHeader("X-API-Key")).isFalse();
        assertThat(forwarded.containsHeader("x-api-key")).isFalse();
        assertThat(forwarded.containsHeader("X-Client-Id")).isFalse();
        assertThat(forwarded.getFirst("X-Request-Id")).isEqualTo(requestId.toString());
        assertThat(forwarded.getFirst("Authorization")).isEqualTo("Bearer backend-token");
        assertThat(forwarded.get("X-Custom")).containsExactly("a", "b");
        // The client's request itself is not modified.
        assertThat(exchange.getRequest().getHeaders().getFirst("X-API-Key")).isEqualTo("agw_secret");
    }

    @Test
    void theAuthenticatedClientIdReplacesAnyClientSuppliedValue() {
        UUID clientId = UUID.randomUUID();
        MockServerWebExchange original = MockServerWebExchange.from(MockServerHttpRequest.get("/api/orders")
                .header("x-client-id", "spoofed-lower-case")
                .header("X-CLIENT-ID", "spoofed-upper-case", "and-a-second-value"));
        ServerWebExchange exchange = withRequestContext(original);
        RequestContext.recordClient(exchange, new ClientPrincipal(clientId, UUID.randomUUID()));

        HttpHeaders forwarded = filter.filter(exchange.getRequest().getHeaders(), exchange);

        assertThat(forwarded.get("X-Client-Id")).containsExactly(clientId.toString());
    }

    @Test
    void appliesToRequestsOnly() {
        assertThat(filter.supports(HttpHeadersFilter.Type.REQUEST)).isTrue();
        assertThat(filter.supports(HttpHeadersFilter.Type.RESPONSE)).isFalse();
    }

    /** Runs the real request-context filter so the exchange carries a request id, as in production. */
    private static ServerWebExchange withRequestContext(MockServerWebExchange exchange) {
        AtomicReference<ServerWebExchange> seen = new AtomicReference<>();
        new RequestContextWebFilter(mock(RequestLogRecorder.class), new GatewayMetrics(new SimpleMeterRegistry())).filter(exchange, e -> {
            seen.set(e);
            return Mono.empty();
        }).block();
        return seen.get();
    }
}
