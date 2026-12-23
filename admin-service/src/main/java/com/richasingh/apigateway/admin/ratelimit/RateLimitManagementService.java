package com.richasingh.apigateway.admin.ratelimit;

import com.richasingh.apigateway.admin.backendservice.BackendService;
import com.richasingh.apigateway.admin.backendservice.BackendServiceRepository;
import com.richasingh.apigateway.admin.client.Client;
import com.richasingh.apigateway.admin.client.ClientRepository;
import com.richasingh.apigateway.admin.event.ConfigChange;
import com.richasingh.apigateway.admin.shared.web.ConflictException;
import com.richasingh.apigateway.admin.shared.web.FieldErrorException;
import com.richasingh.apigateway.admin.shared.web.OptimisticVersion;
import com.richasingh.apigateway.admin.shared.web.PageResponse;
import com.richasingh.apigateway.admin.shared.web.ResourceNotFoundException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Rate-limit policy management. A policy targets a client, a service, or a client on one service; the global
 * default is configuration, so a policy without any scope is refused. One policy per scope: the database constraint
 * {@code UNIQUE NULLS NOT DISTINCT (client_id, service_id)} decides, also for concurrent requests.
 */
@Service
@Transactional
public class RateLimitManagementService {

    static final String RESOURCE = "Rate-limit policy";
    static final String SCOPE_REQUIRED = "clientId, serviceId or both are required; the global default is configuration";
    private static final Sort ORDER = Sort.by("createdAt").descending().and(Sort.by("id"));
    private static final Logger log = LoggerFactory.getLogger(RateLimitManagementService.class);

    private final RateLimitConfigRepository policies;
    private final ClientRepository clients;
    private final BackendServiceRepository services;
    private final ApplicationEventPublisher events;

    public RateLimitManagementService(RateLimitConfigRepository policies, ClientRepository clients,
            BackendServiceRepository services, ApplicationEventPublisher events) {
        this.policies = policies;
        this.clients = clients;
        this.services = services;
        this.events = events;
    }

    public RateLimitResponse create(RateLimitRequests.Create request) {
        if (request.clientId() == null && request.serviceId() == null) {
            throw FieldErrorException.invalid("scope", SCOPE_REQUIRED);
        }
        Client client = request.clientId() == null ? null : clients.findById(request.clientId())
                .orElseThrow(() -> FieldErrorException.unknownReference("clientId", "client"));
        BackendService service = request.serviceId() == null ? null : services.findById(request.serviceId())
                .orElseThrow(() -> FieldErrorException.unknownReference("serviceId", "backend service"));
        if (policies.findByScope(request.clientId(), request.serviceId()).isPresent()) {
            throw new ConflictException("A rate-limit policy already exists for this client and service scope.");
        }
        RateLimitConfig policy = new RateLimitConfig(client, service, request.burstCapacity(),
                request.replenishTokens(), request.replenishPeriodSeconds());
        if (Boolean.FALSE.equals(request.enabled())) {
            policy.disable();
        }
        RateLimitConfig saved = policies.saveAndFlush(policy);
        events.publishEvent(ConfigChange.rateLimitsChanged(request.clientId(), request.serviceId()));
        log.info("Rate-limit policy {} created (client {}, service {})", saved.getId(), request.clientId(),
                request.serviceId());
        return RateLimitResponse.from(saved);
    }

    /**
     * @param clientId  only policies naming this client, if given
     * @param serviceId only policies naming this service, if given
     */
    @Transactional(readOnly = true)
    public PageResponse<RateLimitResponse> list(UUID clientId, UUID serviceId, int page, int size) {
        PageRequest pageRequest = PageRequest.of(page, Math.min(size, PageResponse.MAX_SIZE), ORDER);
        Page<RateLimitConfig> result;
        if (clientId != null && serviceId != null) {
            result = policies.findAllByClient_IdAndService_Id(clientId, serviceId, pageRequest);
        } else if (clientId != null) {
            result = policies.findAllByClient_Id(clientId, pageRequest);
        } else if (serviceId != null) {
            result = policies.findAllByService_Id(serviceId, pageRequest);
        } else {
            result = policies.findAll(pageRequest);
        }
        return PageResponse.of(result, RateLimitResponse::from);
    }

    @Transactional(readOnly = true)
    public RateLimitResponse get(UUID policyId) {
        return RateLimitResponse.from(find(policyId));
    }

    public RateLimitResponse update(UUID policyId, RateLimitRequests.Update request) {
        RateLimitConfig policy = find(policyId);
        OptimisticVersion.require(policy.getVersion(), request.version());
        policy.changeLimits(request.burstCapacity(), request.replenishTokens(), request.replenishPeriodSeconds());
        if (request.enabled()) {
            policy.enable();
        } else {
            policy.disable();
        }
        policies.flush();
        events.publishEvent(ConfigChange.rateLimitsChanged(clientIdOf(policy), serviceIdOf(policy)));
        log.info("Rate-limit policy {} updated", policyId);
        return RateLimitResponse.from(policy);
    }

    public void delete(UUID policyId) {
        RateLimitConfig policy = find(policyId);
        UUID clientId = clientIdOf(policy);
        UUID serviceId = serviceIdOf(policy);
        policies.delete(policy);
        policies.flush();
        events.publishEvent(ConfigChange.rateLimitsChanged(clientId, serviceId));
        log.info("Rate-limit policy {} deleted", policyId);
    }

    private RateLimitConfig find(UUID policyId) {
        return policies.findById(policyId).orElseThrow(() -> new ResourceNotFoundException(RESOURCE));
    }

    private static UUID clientIdOf(RateLimitConfig policy) {
        return policy.getClient() == null ? null : policy.getClient().getId();
    }

    private static UUID serviceIdOf(RateLimitConfig policy) {
        return policy.getService() == null ? null : policy.getService().getId();
    }
}
