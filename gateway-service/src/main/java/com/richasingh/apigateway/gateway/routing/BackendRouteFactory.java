package com.richasingh.apigateway.gateway.routing;

import com.richasingh.apigateway.common.ssrf.UnsafeUrlException;
import com.richasingh.apigateway.common.ssrf.UrlSafetyPolicy;
import java.net.ConnectException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.OrderedGatewayFilter;
import org.springframework.cloud.gateway.filter.factory.RetryGatewayFilterFactory;
import org.springframework.cloud.gateway.filter.factory.SpringCloudCircuitBreakerFilterFactory;
import org.springframework.cloud.gateway.filter.factory.StripPrefixGatewayFilterFactory;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.RouteMetadataUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Turns one row of {@code backend_services} into a Spring Cloud Gateway {@link Route} (architecture section 3.1):
 *
 * <ul>
 *   <li><b>Predicate:</b> the path equals the prefix or lies below it ({@code /api/orders} and
 *       {@code /api/orders/**}), segment by segment, so {@code /api/orders} never matches {@code /api/ordersx}.</li>
 *   <li><b>Order:</b> longer prefixes first, so the most specific service wins.</li>
 *   <li><b>Timeouts:</b> the row's connect and response timeouts as route metadata, read by the routing filter.</li>
 *   <li><b>Filters:</b> circuit breaker (if enabled), retry (if the row has {@code retry_enabled}), then
 *       {@code StripPrefix} (if {@code strip_prefix > 0}).</li>
 * </ul>
 *
 * <p>Rows that must not become routes are skipped with a warning instead of failing the whole table: a target that
 * fails the SSRF syntax check (no DNS is done here; resolution is checked at connection time), or a prefix reserved
 * for the gateway itself ({@code /actuator}).
 */
@Component
public class BackendRouteFactory {

    /** Route metadata key holding the backend service id (for logging and later phases). */
    public static final String SERVICE_ID_METADATA = "service-id";

    /** Route metadata: the service's {@code rate_limit_fail_mode} ({@code OPEN} or {@code CLOSED}). */
    public static final String RATE_LIMIT_FAIL_MODE_METADATA = "rate-limit-fail-mode";

    /** Prefixes owned by the gateway; a backend route there would shadow or expose gateway endpoints. */
    static final Set<String> RESERVED_PREFIXES = Set.of("/actuator");

    private static final Logger log = LoggerFactory.getLogger(BackendRouteFactory.class);

    private final UrlSafetyPolicy policy;
    private final PathRoutePredicateFactory pathPredicates;
    private final StripPrefixGatewayFilterFactory stripPrefix;
    private final RetryGatewayFilterFactory retry;
    private final ObjectProvider<SpringCloudCircuitBreakerFilterFactory> circuitBreaker;
    private final GatewayResilienceProperties resilience;

    public BackendRouteFactory(UrlSafetyPolicy policy, PathRoutePredicateFactory pathPredicates,
                               StripPrefixGatewayFilterFactory stripPrefix, RetryGatewayFilterFactory retry,
                               ObjectProvider<SpringCloudCircuitBreakerFilterFactory> circuitBreaker,
                               GatewayResilienceProperties resilience) {
        this.policy = policy;
        this.pathPredicates = pathPredicates;
        this.stripPrefix = stripPrefix;
        this.retry = retry;
        this.circuitBreaker = circuitBreaker;
        this.resilience = resilience;
    }

    /** @return the route, or empty if the row must not be routed (the reason is logged) */
    public Optional<Route> toRoute(BackendServiceDefinition service) {
        String prefix = service.pathPrefix();
        if (isReserved(prefix)) {
            log.warn("Backend service route '{}' skipped: path prefix {} is reserved for the gateway",
                    service.routeId(), prefix);
            return Optional.empty();
        }
        UrlSafetyPolicy.TargetSyntax target;
        try {
            target = policy.checkSyntax(service.targetUri());
        } catch (UnsafeUrlException ex) {
            // The URL itself is not logged: only the reason, which is enough to find the row by route id.
            log.warn("Backend service route '{}' skipped: target URL refused by the SSRF policy ({})",
                    service.routeId(), ex.getReason());
            return Optional.empty();
        }

        PathRoutePredicateFactory.Config path = new PathRoutePredicateFactory.Config()
                .setPatterns(List.of(prefix, prefix + "/**"));
        Route route = Route.async()
                .id(service.routeId())
                .uri(target.uri())
                .order(-prefix.length())
                .predicate(pathPredicates.apply(path))
                .metadata(RouteMetadataUtils.CONNECT_TIMEOUT_ATTR, service.connectTimeoutMs())
                .metadata(RouteMetadataUtils.RESPONSE_TIMEOUT_ATTR, (long) service.responseTimeoutMs())
                .metadata(SERVICE_ID_METADATA, service.serviceId().toString())
                .metadata(RATE_LIMIT_FAIL_MODE_METADATA, service.rateLimitFailMode().name())
                .filters(filtersFor(service))
                .build();
        return Optional.of(route);
    }

    static boolean isReserved(String prefix) {
        return RESERVED_PREFIXES.stream()
                .anyMatch(reserved -> prefix.equals(reserved) || prefix.startsWith(reserved + "/"));
    }

    private List<GatewayFilter> filtersFor(BackendServiceDefinition service) {
        List<GatewayFilter> filters = new ArrayList<>(3);
        if (resilience.circuitBreaker().enabled()) {
            SpringCloudCircuitBreakerFilterFactory factory = circuitBreaker.getIfAvailable();
            if (factory != null) {
                filters.add(factory.apply(service.routeId(),
                        new SpringCloudCircuitBreakerFilterFactory.Config().setName(service.routeId())));
            } else {
                log.warn("Circuit breaker enabled but no circuit breaker filter is available; route '{}' has none",
                        service.routeId());
            }
        }
        if (service.retryEnabled() && resilience.retry().retries() > 0) {
            filters.add(retry.apply(service.routeId(), retryConfig()));
        }
        if (service.stripPrefix() > 0) {
            filters.add(stripPrefix.apply(config -> config.setParts(service.stripPrefix())));
        }
        List<GatewayFilter> ordered = new ArrayList<>(filters.size());
        for (int i = 0; i < filters.size(); i++) {
            ordered.add(new OrderedGatewayFilter(filters.get(i), i + 1));
        }
        return ordered;
    }

    private RetryGatewayFilterFactory.RetryConfig retryConfig() {
        GatewayResilienceProperties.Retry settings = resilience.retry();
        RetryGatewayFilterFactory.RetryConfig config = new RetryGatewayFilterFactory.RetryConfig()
                .setRetries(settings.retries())
                .setMethods(HttpMethod.GET, HttpMethod.HEAD)
                .setSeries()
                .setStatuses(HttpStatus.BAD_GATEWAY, HttpStatus.SERVICE_UNAVAILABLE)
                // Connection refused and connect timeouts only; response timeouts are not retried.
                .setExceptions(ConnectException.class)
                .setBackoff(settings.firstBackoff(), settings.maxBackoff(), 2);
        config.validate();
        return config;
    }
}
