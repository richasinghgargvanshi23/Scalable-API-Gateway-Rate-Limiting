package com.richasingh.apigateway.admin.backendservice;

import com.richasingh.apigateway.admin.event.ConfigChange;
import com.richasingh.apigateway.admin.shared.web.FieldErrorException;
import com.richasingh.apigateway.admin.shared.web.OptimisticVersion;
import com.richasingh.apigateway.admin.shared.web.PageResponse;
import com.richasingh.apigateway.admin.shared.web.ResourceNotFoundException;
import com.richasingh.apigateway.common.model.RateLimitFailMode;
import com.richasingh.apigateway.common.ssrf.UnsafeUrlException;
import com.richasingh.apigateway.common.ssrf.UrlSafetyPolicy;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Backend service (route) management.
 *
 * <p>Every create and update passes the target URL through {@link UrlSafetyPolicy} (architecture section 8.2, first
 * enforcement point), also when the URL did not change, because the policy may have been tightened since. Uniqueness
 * of name, route id and path prefix is decided by the database constraints.
 *
 * <p>The SSRF check resolves the host name, which can block for as long as DNS takes. It therefore runs
 * <em>before</em> the database transaction is opened (programmatically, through {@link TransactionOperations}), so
 * a slow DNS answer never holds a pooled database connection.
 */
@Service
public class BackendServiceManagementService {

    static final String RESOURCE = "Backend service";
    private static final Sort ORDER = Sort.by("pathPrefix").ascending().and(Sort.by("id"));
    private static final Logger log = LoggerFactory.getLogger(BackendServiceManagementService.class);

    private final BackendServiceRepository services;
    private final UrlSafetyPolicy urlSafetyPolicy;
    private final ApplicationEventPublisher events;
    private final TransactionOperations transactions;

    public BackendServiceManagementService(BackendServiceRepository services, UrlSafetyPolicy urlSafetyPolicy,
            ApplicationEventPublisher events, TransactionOperations transactions) {
        this.services = services;
        this.urlSafetyPolicy = urlSafetyPolicy;
        this.events = events;
        this.transactions = transactions;
    }

    /** SSRF check first (no transaction), then one transaction for the insert. */
    public BackendServiceResponse create(BackendServiceRequests.Create request) {
        requireSafeTarget(request.targetUri());
        return transactions.execute(status -> insert(request));
    }

    private BackendServiceResponse insert(BackendServiceRequests.Create request) {
        BackendService service = new BackendService(request.name(), request.routeId(), request.pathPrefix(),
                request.targetUri());
        service.changeRouting(request.pathPrefix(), request.targetUri(),
                (short) Objects.requireNonNullElse(request.stripPrefix(), 0).intValue());
        service.changeTimeouts(
                Objects.requireNonNullElse(request.connectTimeoutMs(), BackendService.DEFAULT_CONNECT_TIMEOUT_MS),
                Objects.requireNonNullElse(request.responseTimeoutMs(), BackendService.DEFAULT_RESPONSE_TIMEOUT_MS));
        service.changeResilience(Objects.requireNonNullElse(request.retryEnabled(), Boolean.TRUE),
                Objects.requireNonNullElse(request.rateLimitFailMode(), RateLimitFailMode.OPEN));
        if (Boolean.FALSE.equals(request.enabled())) {
            service.disable();
        }
        BackendService saved = services.saveAndFlush(service);
        events.publishEvent(ConfigChange.routesChanged(saved.getId()));
        log.info("Backend service {} ({}) created", saved.getId(), saved.getRouteId());
        return BackendServiceResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public PageResponse<BackendServiceResponse> list(int page, int size) {
        return PageResponse.of(services.findAll(PageRequest.of(page, Math.min(size, PageResponse.MAX_SIZE), ORDER)),
                BackendServiceResponse::from);
    }

    @Transactional(readOnly = true)
    public BackendServiceResponse get(UUID serviceId) {
        return BackendServiceResponse.from(find(serviceId));
    }

    /** SSRF check first (no transaction), then one transaction for the version check and the change. */
    public BackendServiceResponse update(UUID serviceId, BackendServiceRequests.Update request) {
        requireSafeTarget(request.targetUri());
        return transactions.execute(status -> applyUpdate(serviceId, request));
    }

    private BackendServiceResponse applyUpdate(UUID serviceId, BackendServiceRequests.Update request) {
        BackendService service = find(serviceId);
        OptimisticVersion.require(service.getVersion(), request.version());
        service.rename(request.name());
        service.changeRouting(request.pathPrefix(), request.targetUri(), request.stripPrefix().shortValue());
        service.changeTimeouts(request.connectTimeoutMs(), request.responseTimeoutMs());
        service.changeResilience(request.retryEnabled(), request.rateLimitFailMode());
        if (request.enabled()) {
            service.enable();
        } else {
            service.disable();
        }
        services.flush();
        events.publishEvent(ConfigChange.routesChanged(serviceId));
        log.info("Backend service {} updated", serviceId);
        return BackendServiceResponse.from(service);
    }

    /**
     * Deletes the service. The database cascades the deletion to its access grants and rate-limit policies.
     */
    @Transactional
    public void delete(UUID serviceId) {
        BackendService service = find(serviceId);
        services.delete(service);
        services.flush();
        events.publishEvent(ConfigChange.routesChanged(serviceId));
        events.publishEvent(ConfigChange.accessChanged(null, serviceId));
        events.publishEvent(ConfigChange.rateLimitsChanged(null, serviceId));
        log.info("Backend service {} deleted", serviceId);
    }

    private void requireSafeTarget(String targetUri) {
        try {
            urlSafetyPolicy.check(targetUri);
        } catch (UnsafeUrlException ex) {
            throw FieldErrorException.invalid("targetUri", ex.getMessage());
        }
    }

    private BackendService find(UUID serviceId) {
        return services.findById(serviceId).orElseThrow(() -> new ResourceNotFoundException(RESOURCE));
    }
}
