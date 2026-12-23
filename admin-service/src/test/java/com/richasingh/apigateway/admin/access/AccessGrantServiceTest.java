package com.richasingh.apigateway.admin.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.admin.adminuser.AdminRole;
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
import com.richasingh.apigateway.admin.support.TestEntities;
import com.richasingh.apigateway.common.event.ConfigChangeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;

class AccessGrantServiceTest {

    private final ClientServiceAccessRepository grants = mock(ClientServiceAccessRepository.class);
    private final ClientRepository clients = mock(ClientRepository.class);
    private final BackendServiceRepository services = mock(BackendServiceRepository.class);
    private final AdminUserRepository adminUsers = mock(AdminUserRepository.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final AccessGrantService service = new AccessGrantService(grants, clients, services, adminUsers, events);

    private final Client client = TestEntities.client("acme");
    private final BackendService backend = TestEntities.service("orders");
    private final AdminUser admin = TestEntities.withId(new AdminUser("richa", "$2a$04$hash", AdminRole.ADMIN));

    @Test
    void grantRecordsTheAdministratorAndAnnouncesTheChange() {
        when(clients.findById(client.getId())).thenReturn(Optional.of(client));
        when(services.findById(backend.getId())).thenReturn(Optional.of(backend));
        when(adminUsers.findById(admin.getId())).thenReturn(Optional.of(admin));
        when(grants.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        AccessGrantResponse response = service.grant(client.getId(), backend.getId(), admin.getId());

        assertThat(response.clientId()).isEqualTo(client.getId());
        assertThat(response.serviceId()).isEqualTo(backend.getId());
        assertThat(response.grantedBy()).isEqualTo(admin.getId());
        ArgumentCaptor<ConfigChange> change = ArgumentCaptor.forClass(ConfigChange.class);
        verify(events).publishEvent(change.capture());
        assertThat(change.getValue().type()).isEqualTo(ConfigChangeType.ACCESS_CHANGED);
        assertThat(change.getValue().clientId()).isEqualTo(client.getId());
        assertThat(change.getValue().serviceId()).isEqualTo(backend.getId());
    }

    @Test
    void anUnknownClientInTheUrlIs404() {
        when(clients.findById(client.getId())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.grant(client.getId(), backend.getId(), null))
                .isInstanceOf(ResourceNotFoundException.class);
        verify(grants, never()).saveAndFlush(any());
    }

    @Test
    void anUnknownServiceInTheBodyIs422OnServiceId() {
        when(clients.findById(client.getId())).thenReturn(Optional.of(client));
        when(services.findById(backend.getId())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.grant(client.getId(), backend.getId(), null))
                .isInstanceOfSatisfying(FieldErrorException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
                    assertThat(ex.getField()).isEqualTo("serviceId");
                });
        verify(grants, never()).saveAndFlush(any());
    }

    @Test
    void aDuplicateGrantIsAConflict() {
        when(clients.findById(client.getId())).thenReturn(Optional.of(client));
        when(services.findById(backend.getId())).thenReturn(Optional.of(backend));
        when(grants.existsById(new ClientServiceAccessId(client.getId(), backend.getId()))).thenReturn(true);

        assertThatThrownBy(() -> service.grant(client.getId(), backend.getId(), null))
                .isInstanceOf(ConflictException.class);
        verify(grants, never()).saveAndFlush(any());
        verifyNoInteractions(events);
    }

    @Test
    void aDeletedAdministratorLeavesGrantedByEmpty() {
        UUID deletedAdmin = UUID.randomUUID();
        when(clients.findById(client.getId())).thenReturn(Optional.of(client));
        when(services.findById(backend.getId())).thenReturn(Optional.of(backend));
        when(adminUsers.findById(deletedAdmin)).thenReturn(Optional.empty());
        when(grants.saveAndFlush(any())).thenAnswer(call -> call.getArgument(0));

        assertThat(service.grant(client.getId(), backend.getId(), deletedAdmin).grantedBy()).isNull();
    }

    @Test
    void revokeDeletesTheGrantAndAnnouncesIt() {
        ClientServiceAccess grant = new ClientServiceAccess(client, backend, null);
        when(grants.findById(grant.getId())).thenReturn(Optional.of(grant));

        service.revoke(client.getId(), backend.getId());

        verify(grants).delete(grant);
        verify(events).publishEvent(any(ConfigChange.class));
    }

    @Test
    void revokingAMissingGrantIs404() {
        when(grants.findById(any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.revoke(client.getId(), backend.getId()))
                .isInstanceOf(ResourceNotFoundException.class).hasMessage("Access grant not found");
        verifyNoInteractions(events);
    }

    @Test
    void listsRequireAnExistingParent() {
        when(clients.existsById(client.getId())).thenReturn(false);
        when(services.existsById(backend.getId())).thenReturn(false);

        assertThatThrownBy(() -> service.listForClient(client.getId())).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> service.listForService(backend.getId()))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void listForClientMapsEveryGrant() {
        when(clients.existsById(client.getId())).thenReturn(true);
        when(grants.findAllById_ClientId(client.getId()))
                .thenReturn(List.of(new ClientServiceAccess(client, backend, null)));

        assertThat(service.listForClient(client.getId())).singleElement()
                .extracting(AccessGrantResponse::serviceId).isEqualTo(backend.getId());
    }
}
