package com.richasingh.apigateway.admin.analytics;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Limits of the analytics API, {@code admin.analytics.*}. They bound the work one request can cause: every query is
 * restricted to a time range (so it uses an index on {@code created_at}), and every query has a timeout.
 *
 * @param queryTimeout     longest a single SQL statement may run; then the request fails with {@code 503}
 * @param defaultRange     the range used when {@code from} and {@code to} are not given (ending now)
 * @param maxRange         the longest range a request may ask for
 * @param maxBuckets       the most time buckets one volume-over-time series may have
 * @param maxResultWindow  how deep request-log paging may go: {@code (page + 1) * size} must not exceed it
 * @param topLimit         number of clients or services in the "top" lists of the overview and error reports
 * @param breakdownLimit   number of services (or clients) in a client's (or service's) breakdown
 * @param futureTolerance  how far {@code to} may lie in the future (clock differences between machines)
 */
@ConfigurationProperties("admin.analytics")
public record AnalyticsProperties(
        @DefaultValue("10s") Duration queryTimeout,
        @DefaultValue("24h") Duration defaultRange,
        @DefaultValue("31d") Duration maxRange,
        @DefaultValue("1500") int maxBuckets,
        @DefaultValue("10000") int maxResultWindow,
        @DefaultValue("10") int topLimit,
        @DefaultValue("100") int breakdownLimit,
        @DefaultValue("5m") Duration futureTolerance) {

    public AnalyticsProperties {
        requirePositive(queryTimeout, "query-timeout");
        requirePositive(defaultRange, "default-range");
        requirePositive(maxRange, "max-range");
        if (futureTolerance == null || futureTolerance.isNegative()) {
            throw new IllegalArgumentException("admin.analytics.future-tolerance must not be negative");
        }
        if (defaultRange.compareTo(maxRange) > 0) {
            throw new IllegalArgumentException("admin.analytics.default-range must not exceed max-range");
        }
        if (queryTimeout.toSeconds() < 1) {
            throw new IllegalArgumentException("admin.analytics.query-timeout must be at least 1s");
        }
        requireRange(maxBuckets, 10, 100_000, "max-buckets");
        requireRange(maxResultWindow, 100, 1_000_000, "max-result-window");
        requireRange(topLimit, 1, 100, "top-limit");
        requireRange(breakdownLimit, 1, 1_000, "breakdown-limit");
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("admin.analytics." + name + " must be positive");
        }
    }

    private static void requireRange(int value, int min, int max, String name) {
        if (value < min || value > max) {
            throw new IllegalArgumentException("admin.analytics." + name + " must be between " + min + " and " + max);
        }
    }
}
