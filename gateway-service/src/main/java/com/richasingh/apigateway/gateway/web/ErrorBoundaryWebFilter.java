package com.richasingh.apigateway.gateway.web;

import com.richasingh.apigateway.gateway.observability.ManagementRequests;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * The error boundary (architecture section 4.2): turns every failure below it (unknown route, unreachable or slow
 * backend, SSRF refusal, open circuit, unexpected exception) into a consistent Problem Details response through
 * {@link ErrorClassifier} and {@link ProblemResponseWriter}. Clients never see a stack trace, an exception message
 * or a backend address.
 *
 * <p>If the response was already committed (the backend failed mid-stream), nothing can be rewritten: the error is
 * propagated and the connection is closed by the server, which is the only honest signal left.
 *
 * <p>Requests received by the management server ({@link ManagementRequests}) are left to Spring Boot's actuator error
 * handling: they are not gateway traffic and get no gateway Problem Details or outcome.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class ErrorBoundaryWebFilter implements WebFilter {

    private static final Logger log = LoggerFactory.getLogger(ErrorBoundaryWebFilter.class);

    private final ErrorClassifier classifier;
    private final ProblemResponseWriter writer;

    public ErrorBoundaryWebFilter(ErrorClassifier classifier, ProblemResponseWriter writer) {
        this.classifier = classifier;
        this.writer = writer;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (ManagementRequests.isManagementRequest(exchange)) {
            return chain.filter(exchange);
        }
        return chain.filter(exchange).onErrorResume(failure -> handle(exchange, failure));
    }

    private Mono<Void> handle(ServerWebExchange exchange, Throwable failure) {
        GatewayError error = classifier.classify(failure);
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        String routeId = route == null ? "-" : route.getId();
        String requestId = RequestContext.requestId(exchange).map(Object::toString).orElse("-");
        if (exchange.getResponse().isCommitted()) {
            log.warn("Request failed after the response was committed: route={} requestId={} cause={}", routeId,
                    requestId, failure.getClass().getName());
            return Mono.error(failure);
        }
        GatewayRejectionException rejection = ErrorClassifier.findCause(failure, GatewayRejectionException.class);
        if (error == GatewayError.GATEWAY_ERROR) {
            // Unexpected: keep the full exception in the server log for diagnosis (never in the response).
            log.error("Unexpected gateway error: route={} requestId={}", routeId, requestId, failure);
        } else if (error.status().is5xxServerError()) {
            Throwable cause = rejection != null && rejection.getCause() != null ? rejection.getCause() : failure;
            log.warn("Request failed: code={} outcome={} route={} requestId={} cause={}", error.code(),
                    error.outcome(), routeId, requestId, cause.getClass().getName());
        } else {
            log.debug("Request rejected: outcome={} status={} requestId={}", error.outcome(),
                    error.status().value(), requestId);
        }
        RequestContext.recordOutcome(exchange, error.outcome());
        Duration retryAfter = rejection == null ? null : rejection.retryAfter().orElse(null);
        return writer.write(exchange, error, retryAfter, rejection == null ? Map.of() : rejection.headers());
    }
}
