package com.richasingh.apigateway.gateway.observability;

import com.richasingh.apigateway.gateway.ratelimit.TokenBucketPolicy;
import com.richasingh.apigateway.gateway.web.GatewayOutcome;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Per-request gateway metrics (architecture section 4.7). Every label value comes from a fixed set or is a configured
 * route id; nothing a caller sends (path, query, headers, API key) and no client, service, address or backend URL is
 * ever used as a label, so the number of series stays bounded and nothing sensitive reaches the metrics.
 *
 * <ul>
 *   <li>{@value #REQUESTS} (timer): every API request, labelled {@code route}, {@code method}, {@code outcome},
 *       {@code status_class}.</li>
 *   <li>{@value #REQUEST_DURATION} (timer with fixed latency buckets): the same requests, labelled {@code route}
 *       only, for percentiles per route.</li>
 *   <li>{@value #RATE_LIMIT_DEGRADED} (counter): requests let through without a rate-limit check because Redis was
 *       unavailable (fail-open), labelled {@code route}.</li>
 *   <li>{@value #RATE_LIMIT_DECISIONS} (counter): one per rate-limit decision, labelled {@code outcome}
 *       ({@link RateLimitOutcome}) and {@code scope} (the matched policy kind, or {@code none}).</li>
 * </ul>
 */
@Component
public class GatewayMetrics {

    public static final String REQUESTS = "gateway.requests";
    public static final String REQUEST_DURATION = "gateway.request.duration";
    public static final String RATE_LIMIT_DEGRADED = "gateway.requests.rate_limit_degraded";
    public static final String RATE_LIMIT_DECISIONS = "gateway.ratelimit.decisions";

    /** {@code route} label of requests that matched no route (rejected before routing, or unknown path). */
    public static final String NO_ROUTE = "none";
    /** {@code route} label of a route id that does not have the configured format (never expected). */
    public static final String INVALID_ROUTE = "invalid";
    /** {@code method} label of any non-standard method. */
    public static final String OTHER_METHOD = "OTHER";
    /** {@code scope} label of a decision without a policy. */
    public static final String NO_SCOPE = "none";

    /** The format {@code backend_services.route_id} must have (database check constraint). */
    static final Pattern ROUTE_ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");

    static final Set<String> METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE");

    /** Latency buckets of {@value #REQUEST_DURATION}: 11 per route. */
    static final Duration[] LATENCY_BUCKETS = {
        Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25), Duration.ofMillis(50),
        Duration.ofMillis(100), Duration.ofMillis(250), Duration.ofMillis(500), Duration.ofSeconds(1),
        Duration.ofMillis(2500), Duration.ofSeconds(5), Duration.ofSeconds(10)};

    /** Result of the rate-limit step for one request. */
    public enum RateLimitOutcome {
        /** A token was taken; the request proceeds. */
        ALLOWED,
        /** The bucket was empty: 429. */
        REJECTED,
        /** No stored policy and no default policy applies; the request is not limited. */
        NO_POLICY,
        /** Redis unavailable (or policies not loaded yet), service in fail-open mode: let through unchecked. */
        FAIL_OPEN,
        /** Redis unavailable (or policies not loaded yet), service in fail-closed mode: 503. */
        FAIL_CLOSED
    }

    private final Meter.MeterProvider<Timer> requests;
    private final Meter.MeterProvider<Timer> duration;
    private final Meter.MeterProvider<Counter> degraded;
    private final Meter.MeterProvider<Counter> decisions;

    public GatewayMetrics(MeterRegistry registry) {
        this.requests = Timer.builder(REQUESTS)
                .description("API requests handled by the gateway")
                .withRegistry(registry);
        this.duration = Timer.builder(REQUEST_DURATION)
                .description("Latency of API requests per route, with fixed buckets")
                .serviceLevelObjectives(LATENCY_BUCKETS)
                .withRegistry(registry);
        this.degraded = Counter.builder(RATE_LIMIT_DEGRADED)
                .description("Requests let through without a rate-limit check because Redis was unavailable")
                .withRegistry(registry);
        this.decisions = Counter.builder(RATE_LIMIT_DECISIONS)
                .description("Rate-limit decisions")
                .withRegistry(registry);
    }

    /** Records one finished API request. Never throws. */
    public void recordRequest(String routeId, String method, GatewayOutcome outcome, int status, long durationNanos,
            boolean rateLimitDegraded) {
        String route = routeLabel(routeId);
        long nanos = Math.max(durationNanos, 0);
        requests.withTags(Tags.of("route", route, "method", methodLabel(method), "outcome", outcome.name(),
                "status_class", statusClass(status))).record(nanos, TimeUnit.NANOSECONDS);
        duration.withTags(Tags.of("route", route)).record(nanos, TimeUnit.NANOSECONDS);
        if (rateLimitDegraded) {
            degraded.withTags(Tags.of("route", route)).increment();
        }
    }

    /** Records one rate-limit decision; {@code scope} is {@code null} when no policy was resolved. */
    public void recordRateLimitDecision(RateLimitOutcome outcome, TokenBucketPolicy.Scope scope) {
        decisions.withTags(Tags.of("outcome", outcome.name(), "scope", scope == null ? NO_SCOPE : scope.name()))
                .increment();
    }

    static String routeLabel(String routeId) {
        if (routeId == null) {
            return NO_ROUTE;
        }
        return ROUTE_ID.matcher(routeId).matches() ? routeId : INVALID_ROUTE;
    }

    static String methodLabel(String method) {
        if (method == null) {
            return OTHER_METHOD;
        }
        String upper = method.toUpperCase(Locale.ROOT);
        return METHODS.contains(upper) ? upper : OTHER_METHOD;
    }

    static String statusClass(int status) {
        return status >= 100 && status <= 599 ? (status / 100) + "xx" : "other";
    }
}
