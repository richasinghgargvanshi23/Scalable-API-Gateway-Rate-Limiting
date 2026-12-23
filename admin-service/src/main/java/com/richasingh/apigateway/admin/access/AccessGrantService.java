package com.richasingh.apigateway.admin.access;

import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.adminuser.AdminUserRepository;
import com.richasingh.apigateway.admin.backendservice.BackendService;
import com.richasingh.apigateway.admin.backendservice.BackendServiceRepository;
import com.richasingh.apigateway.admin.client.Client;
import com.richasingh.apigateway.admin.client.ClientRepository;
import com.richasingh.apigateway.admin.event.ConfigChange;
import com.richasingh.apigateway.admin.shared.web.ConflictException;
import com.richasingh.apigateway.admin.shared.web.FieldErrorException;
import com.richasingh.apigateway.admin.shared.web.ResourceNotFoundException;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Client-to-service access grants: a client may only call the services it has been granted (enforced by the
 * gateway in a later phase).
 *
 * <p>A duplicate grant is reported as 409. The existence check gives a clear message in the normal case; the
 * composite primary key still decides when two identical grants race, and that violation is translated to the same
 * 409 by the error handler.
 */
@Service
@Transactional
public class AccessGrantService {

    static final String RESOURCE = "Access grant";
    private static final Comparator<ClientServiceAccess> ORDER = Comparator
            .comparing(ClientServiceAccess::getGrantedAt, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(grant -> grant.getId().getServiceId())
            .thenComparing(grant -> grant.getId().getClientId());
    private static final Logger log = LoggerFactory.getLogger(AccessGrantService.class);

    private final ClientServiceAccessRepository grants;
    private final ClientRepository clients;
    private final BackendServiceRepository services;
    private final AdminUserRepository adminUsers;
    private final ApplicationEventPublisher events;

    public AccessGrantService(ClientServiceAccessRepository grants, ClientRepository clients,
            BackendServiceRepository services, AdminUserRepository adminUsers, ApplicationEventPublisher events) {
        this.grants = grants;
        this.clients = clients;
        this.services = services;
        this.adminUsers = adminUsers;
        this.events = events;
    }

    /**
     * @param adminId the granting administrator (from the token), or {@code null} if unknown
     */
    public AccessGrantResponse grant(UUID clientId, UUID serviceId, UUID adminId) {
        Client client = clients.findById(clientId).orElseThrow(() -> new ResourceNotFoundException("Client"));
        BackendService service = services.findById(serviceId)
                .orElseThrow(() -> FieldErrorException.unknownReference("serviceId", "backend service"));
        if (grants.existsById(new ClientServiceAccessId(clientId, serviceId))) {
            throw new ConflictException("The client already has access to this service.");
        }
        AdminUser grantedBy = adminId == null ? null : adminUsers.findById(adminId).orElse(null);
        ClientServiceAccess grant = grants.saveAndFlush(new ClientServiceAccess(client, service, grantedBy));
        events.publishEvent(ConfigChange.accessChanged(clientId, serviceId));
        log.info("Client {} granted access to service {} by admin {}", clientId, serviceId, adminId);
        return AccessGrantResponse.from(grant);
    }

    @Transactional(readOnly = true)
    public List<AccessGrantResponse> listForClient(UUID clientId) {
        if (!clients.existsById(clientId)) {
            throw new ResourceNotFoundException("Client");
        }
        return grants.findAllById_ClientId(clientId).stream().sorted(ORDER).map(AccessGrantResponse::from).toList();
    }

    @Transactional(readOnly = true)
    public List<AccessGrantResponse> listForService(UUID serviceId) {
        if (!services.existsById(serviceId)) {
            throw new ResourceNotFoundException("Backend service");
        }
        return grants.findAllById_ServiceId(serviceId).stream().sorted(ORDER).map(AccessGrantResponse::from).toList();
    }

    @Transactional(readOnly = true)
    public AccessGrantResponse get(UUID clientId, UUID serviceId) {
        return AccessGrantResponse.from(find(clientId, serviceId));
    }

    public void revoke(UUID clientId, UUID serviceId) {
        ClientServiceAccess grant = find(clientId, serviceId);
        grants.delete(grant);
        grants.flush();
        events.publishEvent(ConfigChange.accessChanged(clientId, serviceId));
        log.info("Access of client {} to service {} revoked", clientId, serviceId);
    }

    private ClientServiceAccess find(UUID clientId, UUID serviceId) {
        return grants.findById(new ClientServiceAccessId(clientId, serviceId))
                .orElseThrow(() -> new ResourceNotFoundException(RESOURCE));
    }
}
