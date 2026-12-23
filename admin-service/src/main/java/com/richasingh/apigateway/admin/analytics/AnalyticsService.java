package com.richasingh.apigateway.admin.analytics;

import com.richasingh.apigateway.admin.analytics.AnalyticsRepository.Filter;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.ClientAnalytics;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.ErrorAnalytics;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.Overview;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.RequestLogView;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.ServiceAnalytics;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.TimeBucket;
import com.richasingh.apigateway.admin.analytics.AnalyticsResponses.Window;
import com.richasingh.apigateway.admin.shared.web.FieldErrorException;
import com.richasingh.apigateway.admin.shared.web.PageResponse;
import com.richasingh.apigateway.admin.shared.web.ResourceNotFoundException;
import com.richasingh.apigateway.common.model.RequestOutcome;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Analytics over the request logs written by the gateway. Read-only; each request runs in one read-only
 * transaction, so all figures of a response come from the same snapshot (PostgreSQL REPEATABLE READ).
 *
 * <p>The figures cover what was stored. Request logging is best-effort (at most once): records that the gateway
 * dropped (full buffer, shutdown timeout, crash) are missing, and health checks are never stored.
 */
@Service
@Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
public class AnalyticsService {

    /** HTTP methods are stored in upper case ({@code OTHER} for non-standard ones). */
    private static final Pattern METHOD = Pattern.compile("[A-Z]{1,10}");

    private final AnalyticsRepository repository;
    private final AnalyticsProperties limits;

    public AnalyticsService(AnalyticsRepository repository, AnalyticsProperties limits) {
        this.repository = repository;
        this.limits = limits;
    }

    public Overview overview(AnalyticsWindow window) {
        Filter filter = Filter.of(window);
        return new Overview(Window.of(window), repository.summary(filter), repository.statusCodes(filter),
                repository.outcomes(filter), timeSeries(filter), repository.clients(filter, limits.topLimit()),
                repository.services(filter, limits.topLimit()));
    }

    public ClientAnalytics client(UUID clientId, AnalyticsWindow window) {
        String name = repository.clientName(clientId).orElseThrow(() -> new ResourceNotFoundException("Client"));
        Filter filter = Filter.of(window).forClient(clientId);
        return new ClientAnalytics(clientId, name, Window.of(window), repository.summary(filter),
                repository.statusCodes(filter), repository.outcomes(filter), timeSeries(filter),
                repository.services(filter, limits.breakdownLimit()));
    }

    public ServiceAnalytics service(UUID serviceId, AnalyticsWindow window) {
        String[] service = repository.serviceNameAndRoute(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Backend service"));
        Filter filter = Filter.of(window).forService(serviceId);
        return new ServiceAnalytics(serviceId, service[0], service[1], Window.of(window), repository.summary(filter),
                repository.statusCodes(filter), repository.outcomes(filter), timeSeries(filter),
                repository.clients(filter, limits.breakdownLimit()));
    }

    public ErrorAnalytics errors(AnalyticsWindow window, UUID clientId, UUID serviceId) {
        Filter all = new Filter(window, clientId, serviceId, false, null, null, null);
        Filter failed = all.failed();
        long total = repository.count(all);
        long failedCount = repository.count(failed);
        return new ErrorAnalytics(Window.of(window), total, failedCount, AnalyticsRepository.rate(failedCount, total),
                repository.outcomes(failed), repository.statusCodes(failed), timeSeries(failed),
                repository.services(failed, limits.topLimit()), repository.clients(failed, limits.topLimit()));
    }

    /**
     * One page of stored requests, newest first. Paging is limited to the first {@code max-result-window} rows of
     * the range (deep {@code OFFSET}s get slow); narrow the range or the filters to see older rows.
     */
    public PageResponse<RequestLogView> requests(AnalyticsWindow window, UUID clientId, UUID serviceId,
            RequestOutcome outcome, Integer statusCode, String method, int page, int size) {
        if (statusCode != null && (statusCode < 100 || statusCode > 599)) {
            throw FieldErrorException.invalid("statusCode", "must be between 100 and 599");
        }
        String normalisedMethod = method == null || method.isBlank() ? null : method.strip();
        if (normalisedMethod != null && !METHOD.matcher(normalisedMethod).matches()) {
            throw FieldErrorException.invalid("method", "must be 1 to 10 upper-case letters, for example GET");
        }
        long offset = (long) page * size;
        if (offset + size > limits.maxResultWindow()) {
            throw FieldErrorException.invalid("page", "(page + 1) * size must not exceed "
                    + limits.maxResultWindow() + "; narrow the time range or add filters");
        }
        Filter filter = new Filter(window, clientId, serviceId, false, outcome, statusCode, normalisedMethod);
        long total = repository.count(filter);
        List<RequestLogView> content = offset >= total ? List.of() : repository.requests(filter, size, offset);
        int totalPages = (int) Math.min(Integer.MAX_VALUE, (total + size - 1) / size);
        return new PageResponse<>(content, page, size, total, totalPages);
    }

    /** Every bucket of the window, in order, with zeros where nothing was logged. */
    private List<TimeBucket> timeSeries(Filter filter) {
        AnalyticsWindow window = filter.window();
        Map<Instant, TimeBucket> stored = repository.timeSeries(filter);
        long step = window.interval().length().toMillis();
        long origin = Instant.parse("2000-01-01T00:00:00Z").toEpochMilli();
        long first = origin + Math.floorDiv(window.from().toEpochMilli() - origin, step) * step;
        List<TimeBucket> series = new ArrayList<>();
        for (long start = first; start < window.to().toEpochMilli(); start += step) {
            Instant bucket = Instant.ofEpochMilli(start);
            series.add(stored.getOrDefault(bucket, new TimeBucket(bucket, 0, 0, null)));
        }
        return series;
    }
}
