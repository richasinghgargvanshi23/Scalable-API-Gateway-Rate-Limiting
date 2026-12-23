package com.richasingh.apigateway.gateway.auth;

import com.richasingh.apigateway.gateway.clientcontext.ClientPrincipal;
import com.richasingh.apigateway.gateway.routing.BackendRouteFactory;
import com.richasingh.apigateway.gateway.web.GatewayError;
import com.richasingh.apigateway.gateway.web.GatewayRejectionException;
import com.richasingh.apigateway.gateway.web.RequestContext;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Service-level access control (architecture section 4.2): after the route has been matched, the authenticated
 * client must hold a grant for the route's backend service, and the service must still be enabled. Otherwise the
 * request is refused with 403 {@code FORBIDDEN_SERVICE} before anything is sent to the backend.
 *
 * <p>Runs before the route's own filters (circuit breaker, retry, prefix stripping), so a refusal is never retried
 * and never counted as a backend failure. Fails closed: no authenticated client, a route without a service id, or
 * grants that cannot be loaded all refuse the request.
 */
@Component
public class ServiceAccessGlobalFilter implements GlobalFilter, Ordered {

    /** After Spring Cloud Gateway's request-body caching filters, before every route filter (orders 1 and up). */
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 2_000;

    private static final Logger log = LoggerFactory.getLogger(ServiceAccessGlobalFilter.class);

    private final AccessGrantCache grants;

    public ServiceAccessGlobalFilter(AccessGrantCache grants) {
        this.grants = grants;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ClientPrincipal client = RequestContext.client(exchange).orElse(null);
        if (client == null) {
            return Mono.error(new GatewayRejectionException(GatewayError.AUTH_MISSING));
        }
        UUID serviceId = serviceIdOf(exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR));
        if (serviceId == null) {
            return Mono.error(new GatewayRejectionException(GatewayError.FORBIDDEN_SERVICE));
        }
        return grants.callableServices(client.clientId())
                // Only the grant lookup is mapped: backend failures further down keep their own classification.
                .onErrorMap(failure -> new GatewayRejectionException(GatewayError.AUTH_UNAVAILABLE, null, failure))
                .flatMap(callable -> {
                    if (callable.contains(serviceId)) {
                        return chain.filter(exchange);
                    }
                    log.debug("Access refused: clientId={} serviceId={}", client.clientId(), serviceId);
                    return Mono.error(new GatewayRejectionException(GatewayError.FORBIDDEN_SERVICE));
                });
    }

    /** The backend service id stored in the route's metadata; {@code null} if missing or invalid. */
    public static UUID serviceIdOf(Route route) {
        if (route == null || !(route.getMetadata().get(BackendRouteFactory.SERVICE_ID_METADATA) instanceof String id)) {
            return null;
        }
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
