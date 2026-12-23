package com.richasingh.apigateway.gateway.observability;

import com.richasingh.apigateway.common.event.ConfigChangeType;
import com.richasingh.apigateway.common.management.ManagementToken;
import com.richasingh.apigateway.gateway.auth.AuthFailureThrottle;
import com.richasingh.apigateway.gateway.auth.CredentialCache;
import com.richasingh.apigateway.gateway.events.ConfigChangeListener;
import com.richasingh.apigateway.gateway.ratelimit.RateLimitPolicyStore;
import com.richasingh.apigateway.gateway.ratelimit.TokenBucketRateLimiter;
import com.richasingh.apigateway.gateway.routing.BackendRouteLocator;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.core.instrument.config.MeterFilter;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Observability wiring of the gateway (Phase 10, architecture section 4.7).
 *
 * <ul>
 *   <li>The management token ({@link GatewayManagementProperties}), validated at startup.</li>
 *   <li>Meters for state the components keep themselves: route and policy loads, Redis rate-limit calls and circuit
 *       breaker, credential lookups, the failed-attempt throttle and configuration events. They are read when
 *       Prometheus scrapes, so they cost nothing per request.</li>
 *   <li>Label safety: the number of distinct {@code route} values of {@code gateway.*} meters is capped (a safety
 *       net: route ids are bounded by the configured backend services), and network addresses and ports are removed
 *       from every meter (the Redis client labels its command meters with the Redis address).</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GatewayManagementProperties.class)
public class ObservabilityConfiguration {

    /** Upper bound on distinct {@code route} label values; further values are dropped, not recorded. */
    static final int MAX_ROUTE_LABEL_VALUES = 1000;

    /** Tag keys that hold network addresses or ports (Lettuce metrics and observation conventions). */
    static final Set<String> ADDRESS_TAGS = Set.of("local", "remote", "net.sock.peer.addr", "net.sock.peer.port",
            "net.peer.name", "net.peer.port", "network.peer.address", "network.peer.port", "server.address",
            "server.port", "client.address", "client.port");

    @Bean
    ManagementToken gatewayManagementToken(GatewayManagementProperties properties) {
        return properties.managementToken();
    }

    @Bean
    MeterFilter gatewayRouteLabelLimit() {
        return MeterFilter.maximumAllowableTags("gateway.", "route", MAX_ROUTE_LABEL_VALUES, MeterFilter.deny());
    }

    @Bean
    MeterFilter addressLabelRemoval() {
        return new MeterFilter() {
            @Override
            public Meter.Id map(Meter.Id id) {
                if (id.getTags().stream().noneMatch(tag -> ADDRESS_TAGS.contains(tag.getKey()))) {
                    return id;
                }
                List<Tag> kept = id.getTags().stream().filter(tag -> !ADDRESS_TAGS.contains(tag.getKey())).toList();
                return id.replaceTags(kept);
            }
        };
    }

    @Bean
    MeterBinder gatewayStateMeters(BackendRouteLocator routes, RateLimitPolicyStore policies,
            TokenBucketRateLimiter limiter, CredentialCache credentials, AuthFailureThrottle throttle,
            ConfigChangeListener events) {
        return registry -> {
            // Routes (backend_services).
            Gauge.builder("gateway.routes.active", routes, BackendRouteLocator::activeRoutes)
                    .description("Routes currently served").register(registry);
            FunctionCounter.builder("gateway.routes.reloads", routes, BackendRouteLocator::successfulLoads)
                    .tag("result", "success").description("Route loads from PostgreSQL").register(registry);
            FunctionCounter.builder("gateway.routes.reloads", routes, BackendRouteLocator::failedLoads)
                    .tag("result", "failure").description("Route loads from PostgreSQL").register(registry);
            Gauge.builder("gateway.routes.last_success", routes, BackendRouteLocator::lastSuccessEpochSeconds)
                    .baseUnit("seconds").description("Time of the last successful route load (Unix epoch)")
                    .register(registry);

            // Rate-limit policies (rate_limit_configs).
            Gauge.builder("gateway.ratelimit.policies.active", policies, RateLimitPolicyStore::activePolicies)
                    .description("Stored rate-limit policies in use").register(registry);
            FunctionCounter.builder("gateway.ratelimit.policies.loads", policies, RateLimitPolicyStore::completedLoads)
                    .tag("result", "success").description("Rate-limit policy loads from PostgreSQL")
                    .register(registry);
            FunctionCounter.builder("gateway.ratelimit.policies.loads", policies, RateLimitPolicyStore::failedLoads)
                    .tag("result", "failure").description("Rate-limit policy loads from PostgreSQL")
                    .register(registry);
            Gauge.builder("gateway.ratelimit.policies.last_success", policies,
                            RateLimitPolicyStore::lastSuccessEpochSeconds)
                    .baseUnit("seconds").description("Time of the last successful policy load (Unix epoch)")
                    .register(registry);

            // Redis bucket updates and their circuit breaker.
            for (TokenBucketRateLimiter.CallResult result : TokenBucketRateLimiter.CallResult.values()) {
                FunctionCounter.builder("gateway.ratelimit.redis.calls", limiter, l -> l.calls(result))
                        .tag("result", result.name().toLowerCase(Locale.ROOT))
                        .description("Redis token-bucket updates by result").register(registry);
            }
            TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(limiter.circuitBreakerRegistry()).bindTo(registry);

            // API-key authentication.
            FunctionCounter.builder("gateway.auth.credential_lookups", credentials, CredentialCache::lookups)
                    .description("API-key credential lookups (cache hits and database loads)").register(registry);
            FunctionCounter.builder("gateway.auth.credential_loads", credentials, CredentialCache::loadsFound)
                    .tag("result", "found").description("API-key credential loads from PostgreSQL")
                    .register(registry);
            FunctionCounter.builder("gateway.auth.credential_loads", credentials, CredentialCache::loadsNotFound)
                    .tag("result", "not_found").description("API-key credential loads from PostgreSQL")
                    .register(registry);
            FunctionCounter.builder("gateway.auth.credential_loads", credentials, CredentialCache::loadFailures)
                    .tag("result", "error").description("API-key credential loads from PostgreSQL")
                    .register(registry);
            FunctionCounter.builder("gateway.auth.throttle.unavailable", throttle, AuthFailureThrottle::unavailable)
                    .description("Failed-attempt throttle operations skipped because Redis did not answer")
                    .register(registry);

            // Configuration change events from admin-service.
            for (ConfigChangeType type : ConfigChangeType.values()) {
                FunctionCounter.builder("gateway.config.events", events, e -> e.appliedEvents(type))
                        .tags("type", type.name(), "result", "applied")
                        .description("Configuration change events received").register(registry);
            }
            FunctionCounter.builder("gateway.config.events", events, ConfigChangeListener::malformedEvents)
                    .tags("type", "UNKNOWN", "result", "malformed")
                    .description("Configuration change events received").register(registry);
            FunctionCounter.builder("gateway.config.events", events, ConfigChangeListener::failedEvents)
                    .tags("type", "UNKNOWN", "result", "failed")
                    .description("Configuration change events received").register(registry);
            FunctionCounter.builder("gateway.config.resyncs", events, ConfigChangeListener::resyncs)
                    .description("Cache clears and reloads because a configuration change may have been missed")
                    .register(registry);
            Gauge.builder("gateway.config.subscription.active", events, e -> e.subscriptionActive() ? 1 : 0)
                    .description("1 while the Redis configuration event subscription is established")
                    .register(registry);
            Gauge.builder("gateway.config.version_poll.failing", events, e -> e.versionPollFailing() ? 1 : 0)
                    .description("1 while the configuration version cannot be read from Redis").register(registry);
        };
    }
}
