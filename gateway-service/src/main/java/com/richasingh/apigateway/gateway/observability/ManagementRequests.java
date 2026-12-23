package com.richasingh.apigateway.gateway.observability;

import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.web.server.ServerWebExchange;

/**
 * Recognises requests received by the management server ({@code management.server.port}).
 *
 * <p>Spring Boot runs the management server in a child application context and builds its request pipeline from that
 * context, which also picks up the gateway's own {@code WebFilter}s (logging boundary, error boundary, Spring
 * Security). Requests are told apart by the server namespace of the context that handles them, not by path or port
 * number, so the check also holds with random ports in tests. Such requests are not API traffic: they are neither
 * logged, persisted nor counted in {@code gateway.requests}, and only the management security chain applies to them.
 */
public final class ManagementRequests {

    /** Spring Boot's server namespace of the management server. */
    public static final String SERVER_NAMESPACE = "management";

    /** Matches every request received by the management server, whatever its path. */
    public static final ServerWebExchangeMatcher MATCHER = exchange -> isManagementRequest(exchange)
            ? ServerWebExchangeMatcher.MatchResult.match()
            : ServerWebExchangeMatcher.MatchResult.notMatch();

    private ManagementRequests() {
    }

    public static boolean isManagementRequest(ServerWebExchange exchange) {
        ApplicationContext context = exchange.getApplicationContext();
        return context != null && WebServerApplicationContext.hasServerNamespace(context, SERVER_NAMESPACE);
    }
}
