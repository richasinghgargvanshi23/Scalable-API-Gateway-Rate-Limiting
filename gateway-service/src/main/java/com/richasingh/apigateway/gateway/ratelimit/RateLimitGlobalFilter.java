package com.richasingh.apigateway.gateway.ratelimit;

import com.richasingh.apigateway.common.model.RateLimitFailMode;
import com.richasingh.apigateway.gateway.auth.ServiceAccessGlobalFilter;
import com.richasingh.apigateway.gateway.clientcontext.ClientPrincipal;
import com.richasingh.apigateway.gateway.observability.GatewayMetrics;
import com.richasingh.apigateway.gateway.routing.BackendRouteFactory;
import com.richasingh.apigateway.gateway.web.GatewayError;
import com.richasingh.apigateway.gateway.web.GatewayRejectionException;
import com.richasingh.apigateway.gateway.web.RequestContext;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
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
 * Applies the client's rate limit to every routed request (architecture sections 4.2, 5 and 6).
 *
 * <p>Runs right after {@link ServiceAccessGlobalFilter}: only an authenticated client with access to the service
 * reaches it, so unauthenticated or refused requests never take a token from anyone's bucket. It runs before the
 * route's own filters, so a retried request still costs one token and a 429 is never retried or counted by the
 * circuit breaker.
 *
 * <ul>
 *   <li>Allowed: the request proceeds; the response carries {@code X-RateLimit-Limit} (bucket capacity),
 *       {@code X-RateLimit-Remaining} and {@code X-RateLimit-Reset} (seconds until the bucket is full).</li>
 *   <li>Bucket empty: {@code 429 RATE_LIMITED} with the same headers and {@code Retry-After} (seconds until one token
 *       is available).</li>
 *   <li>Redis unavailable, or policies not loaded yet: the service's {@code rate_limit_fail_mode} decides.
 *       {@code OPEN}: the request proceeds without {@code X-RateLimit-*} headers and is logged with
 *       {@code rateLimitDegraded=true}. {@code CLOSED}: {@code 503 RATE_LIMIT_UNAVAILABLE} with {@code Retry-After}.</li>
 * </ul>
 *
 * <p>Every decision is counted once in {@code gateway.ratelimit.decisions} ({@link GatewayMetrics}).
 */
@Component
public class RateLimitGlobalFilter implements GlobalFilter, Ordered {

    public static final int ORDER = ServiceAccessGlobalFilter.ORDER + 1;

    public static final String LIMIT_HEADER = "X-RateLimit-Limit";
    public static final String REMAINING_HEADER = "X-RateLimit-Remaining";
    public static final String RESET_HEADER = "X-RateLimit-Reset";

    private static final Logger log = LoggerFactory.getLogger(RateLimitGlobalFilter.class);

    private final RateLimitPolicyStore policies;
    private final TokenBucketRateLimiter limiter;
    private final RateLimitProperties properties;
    private final GatewayMetrics metrics;

    public RateLimitGlobalFilter(RateLimitPolicyStore policies, TokenBucketRateLimiter limiter,
                                 RateLimitProperties properties, GatewayMetrics metrics) {
        this.policies = policies;
        this.limiter = limiter;
        this.properties = properties;
        this.metrics = metrics;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!properties.enabled()) {
            return chain.filter(exchange);
        }
        ClientPrincipal client = RequestContext.client(exchange).orElse(null);
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        UUID serviceId = ServiceAccessGlobalFilter.serviceIdOf(route);
        if (client == null || serviceId == null) {
            // The access filter has already refused such requests; never let one through unchecked.
            return Mono.error(new GatewayRejectionException(
                    client == null ? GatewayError.AUTH_MISSING : GatewayError.FORBIDDEN_SERVICE));
        }
        RateLimitFailMode failMode = failModeOf(route);
        Optional<RateLimitPolicies> loaded = policies.current();
        if (loaded.isEmpty()) {
            return unavailable(exchange, chain, failMode, null, null);
        }
        Optional<RateLimitPolicies.Resolved> resolved = loaded.get().resolve(client.clientId(), serviceId);
        if (resolved.isEmpty()) {
            metrics.recordRateLimitDecision(GatewayMetrics.RateLimitOutcome.NO_POLICY, null);
            return chain.filter(exchange);
        }
        RateLimitPolicies.Resolved limit = resolved.get();
        // Only a failed bucket update leads to the fail mode; errors further down the chain keep their own meaning.
        return limiter.tryConsume(limit.bucketKey(), limit.policy())
                .map(decision -> decide(exchange, chain, decision, client, serviceId, limit.policy()))
                .onErrorResume(RateLimitUnavailableException.class,
                        failure -> Mono.just(unavailable(exchange, chain, failMode, failure, limit.policy().scope())))
                .flatMap(next -> next);
    }

    private Mono<Void> decide(ServerWebExchange exchange, GatewayFilterChain chain, RateLimitDecision decision,
                              ClientPrincipal client, UUID serviceId, TokenBucketPolicy policy) {
        Map<String, String> headers = headers(decision);
        if (decision.allowed()) {
            metrics.recordRateLimitDecision(GatewayMetrics.RateLimitOutcome.ALLOWED, policy.scope());
            // Set just before commit, so a backend's own X-RateLimit-* headers cannot replace the gateway's.
            exchange.getResponse().beforeCommit(() -> {
                headers.forEach(exchange.getResponse().getHeaders()::set);
                return Mono.empty();
            });
            return chain.filter(exchange);
        }
        metrics.recordRateLimitDecision(GatewayMetrics.RateLimitOutcome.REJECTED, policy.scope());
        log.debug("Rate limited: clientId={} serviceId={} scope={} policyId={}", client.clientId(), serviceId,
                policy.scope(), policy.policyId());
        return Mono.error(new GatewayRejectionException(GatewayError.RATE_LIMITED,
                Duration.ofMillis(Math.max(decision.retryAfterMs(), 1)), null, headers));
    }

    private Mono<Void> unavailable(ServerWebExchange exchange, GatewayFilterChain chain, RateLimitFailMode failMode,
                                   Throwable failure, TokenBucketPolicy.Scope scope) {
        metrics.recordRateLimitDecision(failMode == RateLimitFailMode.OPEN
                ? GatewayMetrics.RateLimitOutcome.FAIL_OPEN : GatewayMetrics.RateLimitOutcome.FAIL_CLOSED, scope);
        if (failMode == RateLimitFailMode.OPEN) {
            RequestContext.recordRateLimitDegraded(exchange);
            return chain.filter(exchange);
        }
        return Mono.error(new GatewayRejectionException(GatewayError.RATE_LIMIT_UNAVAILABLE,
                properties.failClosedRetryAfter(), failure));
    }

    static Map<String, String> headers(RateLimitDecision decision) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(LIMIT_HEADER, Long.toString(decision.limit()));
        headers.put(REMAINING_HEADER, Long.toString(Math.max(decision.remaining(), 0)));
        headers.put(RESET_HEADER, Long.toString(ceilSeconds(decision.resetMs())));
        return headers;
    }

    static long ceilSeconds(long millis) {
        return millis <= 0 ? 0 : (millis + 999) / 1000;
    }

    /** A route without a valid fail mode (never built by the route factory) fails closed. */
    static RateLimitFailMode failModeOf(Route route) {
        Object value = route == null ? null : route.getMetadata().get(BackendRouteFactory.RATE_LIMIT_FAIL_MODE_METADATA);
        if (value instanceof String text) {
            try {
                return RateLimitFailMode.valueOf(text);
            } catch (IllegalArgumentException ignored) {
                // fall through
            }
        }
        return RateLimitFailMode.CLOSED;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
