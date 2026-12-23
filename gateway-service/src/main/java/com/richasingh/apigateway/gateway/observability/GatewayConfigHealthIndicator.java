package com.richasingh.apigateway.gateway.observability;

import com.richasingh.apigateway.gateway.events.ConfigChangeListener;
import com.richasingh.apigateway.gateway.events.ConfigChangeListener.StartupBaseline;
import com.richasingh.apigateway.gateway.ratelimit.RateLimitPolicyStore;
import com.richasingh.apigateway.gateway.ratelimit.RateLimitProperties;
import com.richasingh.apigateway.gateway.routing.BackendRouteLocator;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.ReactiveHealthIndicator;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * The gateway's readiness condition ({@code gatewayConfig} in the {@code readiness} health group): the instance can
 * serve API traffic once its configuration has been loaded from PostgreSQL at least once.
 *
 * <ul>
 *   <li>The configuration-version baseline step of startup has finished ({@link ConfigChangeListener}): the
 *       baseline was read before the initial loads, or Redis could not be read and the first successful read will
 *       reload everything. Redis availability itself does not decide readiness.</li>
 *   <li>Routes have been loaded successfully at least once (zero routes is a valid configuration).</li>
 *   <li>If rate limiting is enabled, rate-limit policies have been loaded successfully at least once.</li>
 * </ul>
 *
 * <p>Until then it reports {@code OUT_OF_SERVICE} (readiness answers 503). After that it stays {@code UP}: PostgreSQL
 * and Redis outages do not make the instance unready, because it keeps serving from its cached configuration and
 * each service's rate-limit fail mode decides what happens without Redis (architecture section 6). Taking every
 * instance out of the load balancer during such an outage would turn a partial degradation into a full outage.
 * The check only reads in-memory flags; it never calls PostgreSQL or Redis.
 */
@Component("gatewayConfigHealthIndicator")
public class GatewayConfigHealthIndicator implements ReactiveHealthIndicator {

    private final BackendRouteLocator routes;
    private final RateLimitPolicyStore policies;
    private final RateLimitProperties rateLimit;
    private final ConfigChangeListener configEvents;

    public GatewayConfigHealthIndicator(BackendRouteLocator routes, RateLimitPolicyStore policies,
            RateLimitProperties rateLimit, ConfigChangeListener configEvents) {
        this.routes = routes;
        this.policies = policies;
        this.rateLimit = rateLimit;
        this.configEvents = configEvents;
    }

    @Override
    public Mono<Health> health() {
        boolean routesLoaded = routes.hasLoadedRoutes();
        boolean policiesLoaded = !rateLimit.enabled() || policies.current().isPresent();
        StartupBaseline baseline = configEvents.startupBaseline();
        boolean baselineDone = baseline != StartupBaseline.PENDING;
        Health.Builder health = baselineDone && routesLoaded && policiesLoaded ? Health.up() : Health.outOfService();
        return Mono.just(health
                .withDetail("configVersionBaseline", switch (baseline) {
                    case PENDING -> "pending";
                    case ESTABLISHED -> "read before the initial loads";
                    case UNAVAILABLE -> "Redis unreadable at startup; reload on first read";
                })
                .withDetail("routesLoaded", routesLoaded)
                .withDetail("rateLimitPoliciesLoaded", rateLimit.enabled() ? policiesLoaded : "rate limiting disabled")
                .build());
    }
}
