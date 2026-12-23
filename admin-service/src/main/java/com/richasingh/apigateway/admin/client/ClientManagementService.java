package com.richasingh.apigateway.admin.client;

import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.adminuser.AdminUserRepository;
import com.richasingh.apigateway.admin.event.ConfigChange;
import com.richasingh.apigateway.admin.shared.web.OptimisticVersion;
import com.richasingh.apigateway.admin.shared.web.PageResponse;
import com.richasingh.apigateway.admin.shared.web.ResourceNotFoundException;
import com.richasingh.apigateway.common.model.ClientStatus;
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
 * Client management. Every write runs in one transaction and is flushed before the method returns, so constraint
 * violations surface here (and are translated into 409 responses) instead of at commit time.
 *
 * <p>Name uniqueness is not checked with a query first: two concurrent requests could both pass such a check. The
 * case-insensitive unique index {@code uk_clients_name_lower} decides, and the violation is translated.
 */
@Service
@Transactional
public class ClientManagementService {

    static final String RESOURCE = "Client";
    private static final Sort ORDER = Sort.by("name").ascending().and(Sort.by("id"));
    private static final Logger log = LoggerFactory.getLogger(ClientManagementService.class);

    private final ClientRepository clients;
    private final AdminUserRepository adminUsers;
    private final ApplicationEventPublisher events;

    public ClientManagementService(ClientRepository clients, AdminUserRepository adminUsers,
            ApplicationEventPublisher events) {
        this.clients = clients;
        this.adminUsers = adminUsers;
        this.events = events;
    }

    /**
     * @param adminId the creating administrator (from the token), or {@code null} if unknown
     */
    public ClientResponse create(ClientRequests.Create request, UUID adminId) {
        AdminUser createdBy = adminId == null ? null : adminUsers.findById(adminId).orElse(null);
        Client client = clients.saveAndFlush(
                new Client(request.name(), request.description(), request.contactEmail(), createdBy));
        log.info("Client {} created by admin {}", client.getId(), adminId);
        return ClientResponse.from(client);
    }

    @Transactional(readOnly = true)
    public PageResponse<ClientResponse> list(ClientStatus status, int page, int size) {
        PageRequest pageRequest = PageRequest.of(page, Math.min(size, PageResponse.MAX_SIZE), ORDER);
        Page<Client> result = status == null ? clients.findAll(pageRequest)
                : clients.findAllByStatus(status, pageRequest);
        return PageResponse.of(result, ClientResponse::from);
    }

    @Transactional(readOnly = true)
    public ClientResponse get(UUID clientId) {
        return ClientResponse.from(find(clientId));
    }

    public ClientResponse update(UUID clientId, ClientRequests.Update request) {
        Client client = find(clientId);
        OptimisticVersion.require(client.getVersion(), request.version());
        client.updateDetails(request.name(), request.description(), request.contactEmail());
        clients.flush();
        events.publishEvent(ConfigChange.clientChanged(clientId));
        log.info("Client {} updated", clientId);
        return ClientResponse.from(client);
    }

    /** Blocks every request of the client, whatever key it uses. Idempotent. */
    public ClientResponse suspend(UUID clientId) {
        Client client = find(clientId);
        client.suspend();
        clients.flush();
        events.publishEvent(ConfigChange.clientChanged(clientId));
        log.info("Client {} suspended", clientId);
        return ClientResponse.from(client);
    }

    /** Re-enables a suspended client. Idempotent. */
    public ClientResponse activate(UUID clientId) {
        Client client = find(clientId);
        client.activate();
        clients.flush();
        events.publishEvent(ConfigChange.clientChanged(clientId));
        log.info("Client {} activated", clientId);
        return ClientResponse.from(client);
    }

    /**
     * Deletes the client. The database cascades the deletion to its API keys, access grants and rate-limit
     * policies (request logs are kept: they have no foreign keys).
     */
    public void delete(UUID clientId) {
        Client client = find(clientId);
        clients.delete(client);
        clients.flush();
        events.publishEvent(ConfigChange.clientChanged(clientId));
        events.publishEvent(ConfigChange.accessChanged(clientId, null));
        events.publishEvent(ConfigChange.rateLimitsChanged(clientId, null));
        log.info("Client {} deleted", clientId);
    }

    private Client find(UUID clientId) {
        return clients.findById(clientId).orElseThrow(() -> new ResourceNotFoundException(RESOURCE));
    }
}
