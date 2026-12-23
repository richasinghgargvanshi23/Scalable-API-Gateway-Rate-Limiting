package com.richasingh.apigateway.gateway.routing;

import java.net.URI;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Forwards the client's query string byte for byte. Spring Cloud Gateway builds the backend URL from a parsed
 * parameter map, which keeps every value and its encoding but groups repeated parameters ({@code a=1&b=2&a=3}
 * becomes {@code a=1&a=3&b=2}). Parameter order can matter to a backend (for example signed URLs), so the raw query
 * of the incoming request is put back into the backend URL right after it is built. Nothing else changes: scheme,
 * host, port and path stay exactly as routing produced them.
 */
@Component
public class RawQueryPreservingFilter implements GlobalFilter, Ordered {

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        URI backendUrl = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR);
        String rawQuery = exchange.getRequest().getURI().getRawQuery();
        if (backendUrl != null && rawQuery != null && !rawQuery.equals(backendUrl.getRawQuery())) {
            exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR,
                    withRawQuery(backendUrl, rawQuery));
        }
        return chain.filter(exchange);
    }

    static URI withRawQuery(URI uri, String rawQuery) {
        String text = uri.toString();
        int cut = text.indexOf('?');
        int fragment = text.indexOf('#');
        String base = cut >= 0 ? text.substring(0, cut) : fragment >= 0 ? text.substring(0, fragment) : text;
        // rawQuery comes from a parsed URI, so it is already validly encoded.
        return URI.create(base + "?" + rawQuery);
    }

    /** Right after the gateway has computed the backend URL, before the routing filter sends the request. */
    @Override
    public int getOrder() {
        return RouteToRequestUrlFilter.ROUTE_TO_URL_FILTER_ORDER + 1;
    }
}
