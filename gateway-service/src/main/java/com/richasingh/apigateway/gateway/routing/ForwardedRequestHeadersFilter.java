package com.richasingh.apigateway.gateway.routing;

import com.richasingh.apigateway.gateway.web.RequestContext;
import java.util.List;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

/**
 * Shapes the headers sent to a backend (architecture section 3.2). Applied by Spring Cloud Gateway's routing filter
 * to every proxied request (also to each retry attempt); all other client headers, the method, the query string
 * and the body are forwarded unchanged.
 *
 * <ul>
 *   <li>{@code X-API-Key} is removed: the gateway credential is never passed to a backend.</li>
 *   <li>{@code X-Client-Id} supplied by the client is removed and replaced by the id of the client the gateway
 *       authenticated, so a backend can trust it: a caller cannot choose the value, with any letter case or by
 *       repeating the header.</li>
 *   <li>{@code X-Request-Id} is set to the id assigned by the gateway, for end-to-end correlation.</li>
 * </ul>
 */
@Component
public class ForwardedRequestHeadersFilter implements HttpHeadersFilter, Ordered {

    public static final String API_KEY_HEADER = "X-API-Key";
    public static final String CLIENT_ID_HEADER = "X-Client-Id";

    private static final List<String> REMOVED = List.of(API_KEY_HEADER, CLIENT_ID_HEADER);

    @Override
    public HttpHeaders filter(HttpHeaders input, ServerWebExchange exchange) {
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(input);
        REMOVED.forEach(headers::remove);
        RequestContext.client(exchange)
                .ifPresent(client -> headers.set(CLIENT_ID_HEADER, client.clientId().toString()));
        RequestContext.requestId(exchange)
                .ifPresent(id -> headers.set(RequestContext.REQUEST_ID_HEADER, id.toString()));
        return headers;
    }

    @Override
    public boolean supports(Type type) {
        return type == Type.REQUEST;
    }

    /** After Spring Cloud Gateway's own header filters (forwarded headers, hop-by-hop removal). */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
