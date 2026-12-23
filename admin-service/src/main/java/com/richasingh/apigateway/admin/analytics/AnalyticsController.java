package com.richasingh.apigateway.admin.analytics;

import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.ClientAnalytics;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.ErrorAnalytics;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.Overview;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.RequestLogView;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.ServiceAnalytics;
import com.richasingh.apigateway.admin.analytics.AnalyticsWindow.Interval;
import com.richasingh.apigateway.admin.shared.web.ManagementApi;
import com.richasingh.apigateway.admin.shared.web.PageResponse;
import com.richasingh.apigateway.common.model.RequestOutcome;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only analytics over the gateway's request logs; {@code ADMIN} or {@code VIEWER}.
 *
 * <p>Every endpoint takes a time range {@code [from, to)} as ISO-8601 instants (for example
 * {@code 2026-12-01T00:00:00Z}); without one, the last 24 hours. The range may be at most 31 days and must not end in
 * the future. {@code interval} ({@code MINUTE}, {@code HOUR}, {@code DAY}) sets the bucket size of the time series;
 * without it the finest one giving at most 1500 buckets is used.
 */
@RestController
@ManagementApi
@RequestMapping(AnalyticsController.BASE_PATH)
@PreAuthorize("hasAnyRole('ADMIN', 'VIEWER')")
@Tag(name = "Analytics", description = "Request volume, outcomes, latency and errors from the gateway request logs")
public class AnalyticsController {

    static final String BASE_PATH = "/api/v1/analytics";

    private final AnalyticsService analytics;
    private final AnalyticsProperties limits;
    private final Clock clock;

    public AnalyticsController(AnalyticsService analytics, AnalyticsProperties limits, Clock clock) {
        this.analytics = analytics;
        this.limits = limits;
        this.clock = clock;
    }

    @GetMapping("/overview")
    @Operation(summary = "Totals, success and failure counts, status codes, outcomes, latency, volume over time, "
            + "top clients and services")
    public Overview overview(
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) Interval interval) {
        return analytics.overview(window(from, to, interval));
    }

    @GetMapping("/requests")
    @Operation(summary = "Stored requests, newest first, with optional filters")
    public PageResponse<RequestLogView> requests(
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) UUID clientId,
            @RequestParam(required = false) UUID serviceId,
            @RequestParam(required = false) RequestOutcome outcome,
            @RequestParam(required = false) Integer statusCode,
            @RequestParam(required = false) String method,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = PageResponse.DEFAULT_SIZE) @Min(1) @Max(PageResponse.MAX_SIZE) int size) {
        return analytics.requests(window(from, to, null), clientId, serviceId, outcome, statusCode, method, page,
                size);
    }

    @GetMapping("/clients/{clientId}")
    @Operation(summary = "Usage of one client, with a per-service breakdown; 404 if the client does not exist")
    public ClientAnalytics client(@PathVariable UUID clientId,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) Interval interval) {
        return analytics.client(clientId, window(from, to, interval));
    }

    @GetMapping("/services/{serviceId}")
    @Operation(summary = "Usage of one backend service, with a per-client breakdown; 404 if the service does not exist")
    public ServiceAnalytics service(@PathVariable UUID serviceId,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) Interval interval) {
        return analytics.service(serviceId, window(from, to, interval));
    }

    @GetMapping("/errors")
    @Operation(summary = "Failed requests (every outcome except SUCCESS) by outcome, status, service and client")
    public ErrorAnalytics errors(
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE_TIME) Instant to,
            @RequestParam(required = false) Interval interval,
            @RequestParam(required = false) UUID clientId,
            @RequestParam(required = false) UUID serviceId) {
        return analytics.errors(window(from, to, interval), clientId, serviceId);
    }

    private AnalyticsWindow window(Instant from, Instant to, Interval interval) {
        return AnalyticsWindow.resolve(from, to, interval, clock, limits);
    }
}
