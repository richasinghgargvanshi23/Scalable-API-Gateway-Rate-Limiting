package com.richasingh.apigateway.gateway.web;

import com.richasingh.apigateway.gateway.logging.RequestLogRecorder;
import com.richasingh.apigateway.gateway.observability.GatewayMetrics;
import com.richasingh.apigateway.gateway.observability.ManagementRequests;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * The logging boundary: the outermost gateway filter (architecture section 4.2).
 *
 * <ul>
 *   <li>Assigns the request id: the client's {@code X-Request-Id} if it is a well-formed UUID, otherwise a new one.
 *       It is returned in the response header and forwarded to the backend.</li>
 *   <li>Writes exactly one log line per request when it ends, whatever the outcome, including client aborts
 *       (status 499). The line holds method, path (never the query string), route, status, outcome, duration,
 *       request id and, once authenticated, the client id; never headers, bodies or credentials (section 4.5).</li>
 * </ul>
 *
 * <p>The same values are also handed to {@link RequestLogRecorder}, which buffers a record for {@code request_logs}
 * (Phase 9, best effort, batched; {@code GET /actuator/health} is not persisted), and to {@link GatewayMetrics}
 * ({@code gateway.requests}, Phase 10). Neither call blocks or throws.
 *
 * <p>Requests received by the management server (Prometheus scrapes, health probes; see {@link ManagementRequests})
 * are not API traffic: they pass through without a request id, log line, stored record or request metric.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestContextWebFilter implements WebFilter {

    static final int CLIENT_CLOSED_REQUEST = 499;

    private static final Logger log = LoggerFactory.getLogger("gateway.requests");

    private static final int MAX_LOGGED_PATH_LENGTH = 512;

    private final RequestLogRecorder requestLogs;
    private final GatewayMetrics metrics;

    public RequestContextWebFilter(RequestLogRecorder requestLogs, GatewayMetrics metrics) {
        this.requestLogs = requestLogs;
        this.metrics = metrics;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (ManagementRequests.isManagementRequest(exchange)) {
            return chain.filter(exchange);
        }
        long startNanos = System.nanoTime();
        Instant startedAt = Instant.now();
        UUID requestId = RequestContext.requestIdFrom(
                exchange.getRequest().getHeaders().getFirst(RequestContext.REQUEST_ID_HEADER));
        exchange.getAttributes().put(RequestContext.REQUEST_ID_ATTR, requestId);
        exchange.getResponse().beforeCommit(() -> {
            // Set last, so that a backend's own X-Request-Id header cannot replace or duplicate the gateway's.
            exchange.getResponse().getHeaders().set(RequestContext.REQUEST_ID_HEADER, requestId.toString());
            return Mono.empty();
        });
        return chain.filter(exchange)
                .doFinally(signal -> logRequest(exchange, requestId, signal, startNanos, startedAt));
    }

    private void logRequest(ServerWebExchange exchange, UUID requestId, SignalType signal, long startNanos,
            Instant startedAt) {
        long durationNanos = System.nanoTime() - startNanos;
        long durationMs = durationNanos / 1_000_000;
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        int status;
        GatewayOutcome outcome;
        if (signal == SignalType.CANCEL) {
            status = CLIENT_CLOSED_REQUEST;
            outcome = GatewayOutcome.CLIENT_ABORTED;
        } else {
            HttpStatusCode code = exchange.getResponse().getStatusCode();
            status = code == null ? 200 : code.value();
            outcome = RequestContext.recordedOutcome(exchange)
                    .orElseGet(() -> outcomeOf(status, route != null, signal));
        }
        String path = exchange.getRequest().getPath().value();
        if (path.length() > MAX_LOGGED_PATH_LENGTH) {
            path = path.substring(0, MAX_LOGGED_PATH_LENGTH) + "...";
        }
        String client = RequestContext.client(exchange).map(principal -> principal.clientId().toString())
                .orElse("-");
        log.info("method={} path=\"{}\" route={} status={} outcome={} durationMs={} requestId={} client={} "
                        + "rateLimitDegraded={}",
                exchange.getRequest().getMethod().name(), sanitise(path), route == null ? "-" : route.getId(),
                status, outcome, durationMs, requestId, client, RequestContext.rateLimitDegraded(exchange));
        requestLogs.record(exchange, requestId, startedAt, status, outcome, durationMs);
        recordMetrics(exchange, route, status, outcome, durationNanos);
    }

    private void recordMetrics(ServerWebExchange exchange, Route route, int status, GatewayOutcome outcome,
            long durationNanos) {
        try {
            metrics.recordRequest(route == null ? null : route.getId(), exchange.getRequest().getMethod().name(),
                    outcome, status, durationNanos, RequestContext.rateLimitDegraded(exchange));
        } catch (RuntimeException ex) {
            // A metrics problem must never affect the request; the type only (no path, no values).
            log.warn("Request metrics could not be recorded ({})", ex.getClass().getSimpleName());
        }
    }

    static GatewayOutcome outcomeOf(int status, boolean routed, SignalType signal) {
        if (signal == SignalType.ON_ERROR) {
            return GatewayOutcome.GATEWAY_ERROR;
        }
        if (!routed) {
            if (status == 404) {
                return GatewayOutcome.ROUTE_NOT_FOUND;
            }
            return status >= 500 ? GatewayOutcome.GATEWAY_ERROR
                    : status >= 400 ? GatewayOutcome.REQUEST_REJECTED : GatewayOutcome.SUCCESS;
        }
        if (status >= 500) {
            return GatewayOutcome.UPSTREAM_ERROR;
        }
        return status >= 400 ? GatewayOutcome.UPSTREAM_CLIENT_ERROR : GatewayOutcome.SUCCESS;
    }

    /** Keeps the log line on one line and unambiguous: control characters and quotes are replaced. */
    static String sanitise(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            out.append(Character.isISOControl(c) || c == '"' ? '_' : c);
        }
        return out.toString();
    }
}
