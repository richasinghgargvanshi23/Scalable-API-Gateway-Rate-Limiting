package com.richasingh.apigateway.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

class RawQueryPreservingFilterTest {

    private final RawQueryPreservingFilter filter = new RawQueryPreservingFilter();

    private URI backendUrlAfterFilter(String requestUri, URI routed) {
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.method(HttpMethod.GET, URI.create(requestUri)).build());
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR, routed);
        AtomicReference<URI> seen = new AtomicReference<>();
        filter.filter(exchange, e -> {
            seen.set(e.getAttribute(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR));
            return Mono.empty();
        }).block();
        return seen.get();
    }

    @Test
    void restoresTheOriginalOrderOfRepeatedParameters() {
        URI result = backendUrlAfterFilter("/api/x/items?a=1&b=two%20words&a=3",
                URI.create("http://orders.internal:8080/items?a=1&a=3&b=two%20words"));

        assertThat(result.toString()).isEqualTo("http://orders.internal:8080/items?a=1&b=two%20words&a=3");
    }

    @Test
    void leavesUrlsWithoutAQueryOrWithTheSameQueryUntouched() {
        URI routed = URI.create("http://orders.internal:8080/items");
        assertThat(backendUrlAfterFilter("/api/x/items", routed)).isSameAs(routed);

        URI same = URI.create("http://orders.internal:8080/items?a=1");
        assertThat(backendUrlAfterFilter("/api/x/items?a=1", same)).isSameAs(same);
    }

    @Test
    void keepsSchemeHostPortAndEncodedPath() {
        assertThat(RawQueryPreservingFilter.withRawQuery(
                URI.create("https://orders.internal:8443/a%20b/c?z=9"), "q=%26&r=1").toString())
                .isEqualTo("https://orders.internal:8443/a%20b/c?q=%26&r=1");
        assertThat(RawQueryPreservingFilter.withRawQuery(URI.create("http://h/p"), "x=1").toString())
                .isEqualTo("http://h/p?x=1");
    }
}
