package com.richasingh.apigateway.gateway.web;

import com.richasingh.apigateway.gateway.clientcontext.ClientPrincipal;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.web.server.ServerWebExchange;

/** Per-request values shared by the gateway filters through exchange attributes. */
public final class RequestContext {

    /** Header carrying the request id to the backend and back to the client. */
    public static final String REQUEST_ID_HEADER = "X-Request-Id";

    static final String REQUEST_ID_ATTR = RequestContext.class.getName() + ".requestId";
    static final String OUTCOME_ATTR = RequestContext.class.getName() + ".outcome";
    static final String CLIENT_ATTR = RequestContext.class.getName() + ".client";
    static final String RATE_LIMIT_DEGRADED_ATTR = RequestContext.class.getName() + ".rateLimitDegraded";

    /** Canonical lower- or upper-case UUID text; anything else supplied by a client is replaced. */
    private static final Pattern UUID_TEXT = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private RequestContext() {
    }

    /** The client's {@code X-Request-Id} if it is a well-formed UUID, otherwise a new random one. */
    static UUID requestIdFrom(String header) {
        if (header != null && UUID_TEXT.matcher(header).matches()) {
            return UUID.fromString(header);
        }
        return UUID.randomUUID();
    }

    /** The id assigned by {@link RequestContextWebFilter}; empty only outside a gateway request. */
    public static Optional<UUID> requestId(ServerWebExchange exchange) {
        return Optional.ofNullable(exchange.getAttribute(REQUEST_ID_ATTR));
    }

    /** Set once the API key has been authenticated; the only source of the forwarded {@code X-Client-Id}. */
    public static void recordClient(ServerWebExchange exchange, ClientPrincipal client) {
        exchange.getAttributes().put(CLIENT_ATTR, client);
    }

    /** The authenticated client; empty for unauthenticated requests. */
    public static Optional<ClientPrincipal> client(ServerWebExchange exchange) {
        return Optional.ofNullable(exchange.getAttribute(CLIENT_ATTR));
    }

    /** The request passed without a rate-limit check because Redis was unavailable (fail-open service). */
    public static void recordRateLimitDegraded(ServerWebExchange exchange) {
        exchange.getAttributes().put(RATE_LIMIT_DEGRADED_ATTR, Boolean.TRUE);
    }

    public static boolean rateLimitDegraded(ServerWebExchange exchange) {
        return Boolean.TRUE.equals(exchange.getAttribute(RATE_LIMIT_DEGRADED_ATTR));
    }

    static void recordOutcome(ServerWebExchange exchange, GatewayOutcome outcome) {
        exchange.getAttributes().put(OUTCOME_ATTR, outcome);
    }

    static Optional<GatewayOutcome> recordedOutcome(ServerWebExchange exchange) {
        return Optional.ofNullable(exchange.getAttribute(OUTCOME_ATTR));
    }
}
