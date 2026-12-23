package com.richasingh.apigateway.gateway.web;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Writes a {@link GatewayError} as RFC 9457 Problem Details ({@code application/problem+json}):
 *
 * <pre>{"type":"about:blank","title":"Service Unavailable","status":503,
 *  "detail":"The upstream service is currently unavailable.","code":"UPSTREAM_UNAVAILABLE",
 *  "requestId":"3f0c..."}</pre>
 *
 * <p>Every value is a fixed text, a status number or the request UUID, so no escaping of untrusted input is
 * involved and nothing from the request, the backend or an exception can appear in the body.
 */
@Component
public class ProblemResponseWriter {

    /** Challenge sent with every 401, as HTTP requires; the scheme names the header the key belongs in. */
    static final String API_KEY_CHALLENGE = "ApiKey realm=\"api-gateway\", header=\"X-API-Key\"";

    public Mono<Void> write(ServerWebExchange exchange, GatewayError error) {
        return write(exchange, error, null);
    }

    /**
     * @param retryAfter sent as {@code Retry-After} (whole seconds, at least 1) when not {@code null}
     */
    public Mono<Void> write(ServerWebExchange exchange, GatewayError error, Duration retryAfter) {
        return write(exchange, error, retryAfter, Map.of());
    }

    /**
     * @param headers additional headers set after the response has been cleared (for example {@code X-RateLimit-*})
     */
    public Mono<Void> write(ServerWebExchange exchange, GatewayError error, Duration retryAfter,
                            Map<String, String> headers) {
        ServerHttpResponse response = exchange.getResponse();
        // Drop anything a partially processed request may have set (for example backend headers).
        response.getHeaders().clear();
        response.setStatusCode(error.status());
        response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        response.getHeaders().setCacheControl("no-store");
        String requestId = RequestContext.requestId(exchange).map(Object::toString).orElse(null);
        byte[] body = json(error, requestId).getBytes(StandardCharsets.UTF_8);
        response.getHeaders().setContentLength(body.length);
        if (requestId != null) {
            response.getHeaders().set(RequestContext.REQUEST_ID_HEADER, requestId);
        }
        if (error.status() == HttpStatus.UNAUTHORIZED) {
            response.getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, API_KEY_CHALLENGE);
        }
        if (retryAfter != null) {
            response.getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds(retryAfter)));
        }
        headers.forEach(response.getHeaders()::set);
        if (exchange.getRequest().getMethod() == HttpMethod.HEAD) {
            return response.setComplete();
        }
        DataBuffer buffer = response.bufferFactory().wrap(body);
        return response.writeWith(Mono.just(buffer));
    }

    /** Rounded up, so a client never retries before the block has expired; never 0. */
    static long retryAfterSeconds(Duration retryAfter) {
        long millis = Math.max(retryAfter.toMillis(), 1);
        return (millis + 999) / 1000;
    }

    static String json(GatewayError error, String requestId) {
        StringBuilder json = new StringBuilder(256)
                .append("{\"type\":\"about:blank\",\"title\":\"").append(error.status().getReasonPhrase())
                .append("\",\"status\":").append(error.status().value())
                .append(",\"detail\":\"").append(error.detail())
                .append("\",\"code\":\"").append(error.code()).append('"');
        if (requestId != null) {
            json.append(",\"requestId\":\"").append(requestId).append('"');
        }
        return json.append('}').toString();
    }

}
