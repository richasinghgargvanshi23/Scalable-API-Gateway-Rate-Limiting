package com.richasingh.apigateway.gateway.logging;

import com.richasingh.apigateway.common.model.RequestOutcome;
import com.richasingh.apigateway.gateway.auth.ServiceAccessGlobalFilter;
import com.richasingh.apigateway.gateway.clientcontext.ClientPrincipal;
import com.richasingh.apigateway.gateway.web.ClientAddressResolver;
import com.richasingh.apigateway.gateway.web.GatewayOutcome;
import com.richasingh.apigateway.gateway.web.RequestContext;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

/**
 * Turns a finished request into a {@link RequestLogEntry} and hands it to the buffer. Called once per request by the
 * logging boundary ({@code RequestContextWebFilter}), on the thread that completed the request; it never blocks and
 * never throws.
 *
 * <p>Only allowlisted values are taken from the exchange (architecture section 4.5): no header, query string, body,
 * API key or token. The client and key ids come from the authenticated principal, never from request headers. The
 * record gets its {@code log_id} (UUIDv7) here, once; retries re-send the same id. The stored {@code client_ip} comes
 * from {@link ClientAddressResolver} (the TCP peer, or the client a configured trusted proxy reported).
 *
 * <p>{@code GET /actuator/health} (and its sub-paths) is not persisted: health probes would otherwise dominate the
 * table. It still gets its application log line.
 */
@Component
public class RequestLogRecorder {

    static final String HEALTH_PATH = "/actuator/health";

    private static final Logger log = LoggerFactory.getLogger(RequestLogRecorder.class);

    private final RequestLogBuffer buffer;
    private final RequestLogWriter writer;
    private final RequestLogProperties properties;
    private final ClientAddressResolver clientAddresses;
    private final AtomicLong captureFailures = new AtomicLong();

    /** Trusts no proxy: {@code client_ip} is always the TCP peer address. */
    public RequestLogRecorder(RequestLogBuffer buffer, RequestLogWriter writer, RequestLogProperties properties) {
        this(buffer, writer, properties, ClientAddressResolver.peerOnly());
    }

    @Autowired
    public RequestLogRecorder(RequestLogBuffer buffer, RequestLogWriter writer, RequestLogProperties properties,
            ClientAddressResolver clientAddresses) {
        this.buffer = buffer;
        this.writer = writer;
        this.properties = properties;
        this.clientAddresses = clientAddresses;
    }

    /**
     * Records a finished request.
     *
     * @param startedAt when the request arrived (stored as {@code created_at})
     */
    public void record(ServerWebExchange exchange, UUID requestId, Instant startedAt, int status,
            GatewayOutcome outcome, long durationMs) {
        if (!properties.enabled() || isHealthCheck(exchange)) {
            return;
        }
        try {
            int waiting = buffer.offer(toEntry(exchange, requestId, startedAt, status, outcome, durationMs));
            writer.recordBuffered(waiting);
        } catch (RuntimeException ex) {
            // A logging problem must never affect the response. Only the type: messages could contain the path.
            if (captureFailures.getAndIncrement() == 0) {
                log.warn("A request-log record could not be created ({}); further failures are only counted",
                        ex.getClass().getSimpleName());
            }
        }
    }

    RequestLogEntry toEntry(ServerWebExchange exchange, UUID requestId, Instant startedAt, int status,
            GatewayOutcome outcome, long durationMs) {
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        ClientPrincipal client = RequestContext.client(exchange).orElse(null);
        String routeId = route == null ? null : route.getId();
        if (routeId != null && routeId.length() > RequestLogEntry.MAX_NAME_LENGTH) {
            routeId = routeId.substring(0, RequestLogEntry.MAX_NAME_LENGTH);
        }
        return new RequestLogEntry(
                Uuid7.next(),
                requestId,
                client == null ? null : client.clientId(),
                client == null ? null : client.apiKeyId(),
                ServiceAccessGlobalFilter.serviceIdOf(route),
                routeId,
                RequestLogEntry.normaliseMethod(exchange.getRequest().getMethod().name()),
                RequestLogEntry.normalisePath(exchange.getRequest().getPath().value()),
                status,
                RequestOutcome.valueOf(outcome.name()),
                (int) Math.min(Math.max(durationMs, 0), Integer.MAX_VALUE),
                RequestContext.rateLimitDegraded(exchange),
                clientAddresses.clientAddress(exchange.getRequest()),
                properties.instanceId(),
                startedAt);
    }

    static boolean isHealthCheck(ServerWebExchange exchange) {
        if (exchange.getRequest().getMethod() != HttpMethod.GET) {
            return false;
        }
        String path = exchange.getRequest().getPath().value();
        return path.equals(HEALTH_PATH) || path.startsWith(HEALTH_PATH + "/");
    }

    /** The TCP peer address in a form PostgreSQL's {@code inet} accepts (no IPv6 zone id), or {@code null}. */
    static String clientIp(InetSocketAddress remote) {
        return ClientAddressResolver.peerAddress(remote);
    }

    /** Records that could not be created (never expected; counted so it would show). */
    public long captureFailures() {
        return captureFailures.get();
    }
}
