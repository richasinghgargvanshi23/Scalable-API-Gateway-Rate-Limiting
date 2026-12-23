package com.richasingh.apigateway.gateway.observability;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.gateway.observability.GatewayMetrics.RateLimitOutcome;
import com.richasingh.apigateway.gateway.ratelimit.TokenBucketPolicy;
import com.richasingh.apigateway.gateway.web.GatewayOutcome;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class GatewayMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final GatewayMetrics metrics = new GatewayMetrics(registry);

    @Test
    void aRequestIsRecordedWithItsFourLabelsAndInTheRouteLatencyTimer() {
        metrics.recordRequest("orders", "get", GatewayOutcome.SUCCESS, 200, Duration.ofMillis(30).toNanos(), false);
        metrics.recordRequest("orders", "GET", GatewayOutcome.SUCCESS, 204, Duration.ofMillis(70).toNanos(), false);

        Timer requests = registry.get(GatewayMetrics.REQUESTS).tags("route", "orders", "method", "GET",
                "outcome", "SUCCESS", "status_class", "2xx").timer();
        assertThat(requests.count()).isEqualTo(2);
        assertThat(requests.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(100);
        assertThat(labelNames(requests)).containsExactlyInAnyOrder("route", "method", "outcome", "status_class");

        Timer duration = registry.get(GatewayMetrics.REQUEST_DURATION).tags("route", "orders").timer();
        assertThat(duration.count()).isEqualTo(2);
        assertThat(labelNames(duration)).containsExactly("route");
        assertThat(registry.find(GatewayMetrics.RATE_LIMIT_DEGRADED).counters()).isEmpty();
    }

    @Test
    void theLatencyTimerHasTheElevenFixedBuckets() {
        metrics.recordRequest("orders", "GET", GatewayOutcome.SUCCESS, 200, Duration.ofMillis(30).toNanos(), false);

        CountAtBucket[] buckets = registry.get(GatewayMetrics.REQUEST_DURATION).timer().takeSnapshot()
                .histogramCounts();
        assertThat(Arrays.stream(buckets).map(bucket -> Duration.ofNanos((long) bucket.bucket())))
                .containsExactly(GatewayMetrics.LATENCY_BUCKETS);
        // 30 ms falls in the 50 ms bucket and every larger one.
        Map<Long, Double> cumulative = Arrays.stream(buckets).collect(Collectors.toMap(
                bucket -> (long) bucket.bucket(TimeUnit.MILLISECONDS), CountAtBucket::count));
        assertThat(cumulative.get(25L)).isZero();
        assertThat(cumulative.get(50L)).isEqualTo(1);
        assertThat(cumulative.get(10_000L)).isEqualTo(1);
    }

    @Test
    void degradedRequestsAreCountedPerRoute() {
        metrics.recordRequest("orders", "POST", GatewayOutcome.SUCCESS, 201, 1_000, true);
        metrics.recordRequest("orders", "POST", GatewayOutcome.SUCCESS, 201, 1_000, false);

        assertThat(registry.get(GatewayMetrics.RATE_LIMIT_DEGRADED).tags("route", "orders").counter().count())
                .isEqualTo(1);
    }

    @Test
    void labelValuesAreNormalisedToFixedSets() {
        metrics.recordRequest(null, "PROPFIND", GatewayOutcome.ROUTE_NOT_FOUND, 404, 1, false);
        metrics.recordRequest("Orders/../admin", null, GatewayOutcome.GATEWAY_ERROR, 700, -5, false);

        assertThat(registry.get(GatewayMetrics.REQUESTS).tags("route", GatewayMetrics.NO_ROUTE, "method",
                GatewayMetrics.OTHER_METHOD, "outcome", "ROUTE_NOT_FOUND", "status_class", "4xx").timer().count())
                .isEqualTo(1);
        Timer invalid = registry.get(GatewayMetrics.REQUESTS).tags("route", GatewayMetrics.INVALID_ROUTE,
                "method", GatewayMetrics.OTHER_METHOD, "status_class", "other").timer();
        assertThat(invalid.count()).isEqualTo(1);
        assertThat(invalid.totalTime(TimeUnit.NANOSECONDS)).isZero();
    }

    @Test
    void routeMethodAndStatusLabelsFollowTheirRules() {
        assertThat(GatewayMetrics.routeLabel("billing-v2")).isEqualTo("billing-v2");
        assertThat(GatewayMetrics.routeLabel("a".repeat(64))).isEqualTo("a".repeat(64));
        assertThat(GatewayMetrics.routeLabel("a".repeat(65))).isEqualTo(GatewayMetrics.INVALID_ROUTE);
        assertThat(GatewayMetrics.routeLabel("-orders")).isEqualTo(GatewayMetrics.INVALID_ROUTE);
        assertThat(GatewayMetrics.routeLabel("/api/orders")).isEqualTo(GatewayMetrics.INVALID_ROUTE);
        assertThat(GatewayMetrics.routeLabel("")).isEqualTo(GatewayMetrics.INVALID_ROUTE);

        for (String method : GatewayMetrics.METHODS) {
            assertThat(GatewayMetrics.methodLabel(method.toLowerCase())).isEqualTo(method);
        }
        assertThat(GatewayMetrics.methodLabel("BREW")).isEqualTo(GatewayMetrics.OTHER_METHOD);

        assertThat(GatewayMetrics.statusClass(100)).isEqualTo("1xx");
        assertThat(GatewayMetrics.statusClass(302)).isEqualTo("3xx");
        assertThat(GatewayMetrics.statusClass(429)).isEqualTo("4xx");
        assertThat(GatewayMetrics.statusClass(599)).isEqualTo("5xx");
        assertThat(GatewayMetrics.statusClass(0)).isEqualTo("other");
        assertThat(GatewayMetrics.statusClass(600)).isEqualTo("other");
    }

    @Test
    void rateLimitDecisionsCarryOutcomeAndScopeOnly() {
        metrics.recordRateLimitDecision(RateLimitOutcome.ALLOWED, TokenBucketPolicy.Scope.CLIENT);
        metrics.recordRateLimitDecision(RateLimitOutcome.ALLOWED, TokenBucketPolicy.Scope.CLIENT);
        metrics.recordRateLimitDecision(RateLimitOutcome.NO_POLICY, null);

        Counter allowed = registry.get(GatewayMetrics.RATE_LIMIT_DECISIONS)
                .tags("outcome", "ALLOWED", "scope", "CLIENT").counter();
        assertThat(allowed.count()).isEqualTo(2);
        assertThat(labelNames(allowed)).containsExactlyInAnyOrder("outcome", "scope");
        assertThat(registry.get(GatewayMetrics.RATE_LIMIT_DECISIONS)
                .tags("outcome", "NO_POLICY", "scope", GatewayMetrics.NO_SCOPE).counter().count()).isEqualTo(1);
    }

    private static Set<String> labelNames(Meter meter) {
        return meter.getId().getTags().stream().map(tag -> tag.getKey()).collect(Collectors.toSet());
    }
}
