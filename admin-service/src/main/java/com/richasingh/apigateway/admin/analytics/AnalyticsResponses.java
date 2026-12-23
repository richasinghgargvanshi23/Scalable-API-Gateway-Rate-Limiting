package com.richasingh.apigateway.admin.analytics;

import com.richasingh.apigateway.admin.analytics.AnalyticsWindow.Interval;
import com.richasingh.apigateway.common.model.RequestOutcome;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Response bodies of the analytics API. "Successful" means outcome {@code SUCCESS} (the backend or the gateway
 * answered 1xx-3xx); every other outcome counts as failed, including backend 4xx responses and client aborts.
 */
public final class AnalyticsResponses {

    private AnalyticsResponses() {
    }

    /** The range the figures cover: {@code [from, to)}, and the bucket size of {@code timeSeries}. */
    public record Window(Instant from, Instant to, Interval interval) {

        static Window of(AnalyticsWindow window) {
            return new Window(window.from(), window.to(), window.interval());
        }
    }

    /** Latency in milliseconds; all {@code null} when there were no requests. */
    public record Latency(Double averageMs, Integer minMs, Integer maxMs) {
    }

    public record Summary(long totalRequests, long successfulRequests, long failedRequests, double successRate,
            long rateLimitedRequests, long rateLimitUnavailableRequests, long rateLimitDegradedRequests,
            Latency latency) {
    }

    public record StatusCount(int statusCode, long count) {
    }

    public record OutcomeCount(RequestOutcome outcome, long count) {
    }

    /** One bucket starting at {@code start} (aligned to UTC); empty buckets are included with zeros. */
    public record TimeBucket(Instant start, long totalRequests, long failedRequests, Double averageLatencyMs) {
    }

    /** {@code clientName} is {@code null} for a client that has since been deleted (logs outlive clients). */
    public record ClientUsage(UUID clientId, String clientName, long totalRequests, long failedRequests,
            long rateLimitedRequests) {
    }

    /** {@code serviceName} and {@code routeId} are {@code null} for a service that has since been deleted. */
    public record ServiceUsage(UUID serviceId, String serviceName, String routeId, long totalRequests,
            long failedRequests, long rateLimitedRequests) {
    }

    public record Overview(Window window, Summary summary, List<StatusCount> statusCodes,
            List<OutcomeCount> outcomes, List<TimeBucket> timeSeries, List<ClientUsage> topClients,
            List<ServiceUsage> topServices) {
    }

    public record ClientAnalytics(UUID clientId, String clientName, Window window, Summary summary,
            List<StatusCount> statusCodes, List<OutcomeCount> outcomes, List<TimeBucket> timeSeries,
            List<ServiceUsage> services) {
    }

    public record ServiceAnalytics(UUID serviceId, String serviceName, String routeId, Window window,
            Summary summary, List<StatusCount> statusCodes, List<OutcomeCount> outcomes, List<TimeBucket> timeSeries,
            List<ClientUsage> clients) {
    }

    /** Failed requests only (every outcome except {@code SUCCESS}). */
    public record ErrorAnalytics(Window window, long totalRequests, long failedRequests, double errorRate,
            List<OutcomeCount> outcomes, List<StatusCount> statusCodes, List<TimeBucket> timeSeries,
            List<ServiceUsage> topServices, List<ClientUsage> topClients) {
    }

    /**
     * One stored request. No credentials exist in the table to expose: no headers, no query string, no API key
     * (only its id), no body.
     */
    public record RequestLogView(long id, UUID logId, UUID requestId, Instant timestamp, String method, String path,
            int statusCode, RequestOutcome outcome, int latencyMs, UUID clientId, UUID apiKeyId, UUID serviceId,
            String routeId, boolean rateLimitDegraded, String clientIp, String gatewayInstance) {
    }
}
