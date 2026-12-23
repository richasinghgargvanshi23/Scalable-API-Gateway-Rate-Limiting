package com.richasingh.apigateway.admin.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.admin.adminuser.AdminRole;
import com.richasingh.apigateway.admin.adminuser.AdminUser;
import com.richasingh.apigateway.admin.adminuser.AdminUserRepository;
import com.richasingh.apigateway.admin.event.ConfigChange;
import com.richasingh.apigateway.admin.shared.web.ConflictException;
import com.richasingh.apigateway.admin.shared.web.PageResponse;
import com.richasingh.apigateway.admin.shared.web.ResourceNotFoundException;
import com.richasingh.apigateway.admin.support.TestEntities;
import com.richasingh.apigateway.common.event.ConfigChangeType;
import com.richasingh.apigateway.common.model.ClientStatus;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

class ClientManagementServiceTest {

    private final ClientRepository clients = mock(ClientRepository.class);
    private final AdminUserRepository adminUsers = mock(AdminUserRepository.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final ClientManagementService service = new ClientManagementService(clients, adminUsers, events);

    @Test
    void createRecordsTheCreatingAdministrator() {
        AdminUser admin = TestEntities.withId(new AdminUser("richa", "$2a$04$hash", AdminRole.ADMIN));
        when(adminUsers.findById(admin.getId())).thenReturn(Optional.of(admin));
        when(clients.saveAndFlush(any())).thenAnswer(call -> TestEntities.withId(call.getArgument(0)));

        ClientResponse created = service.create(
                new ClientRequests.Create("Acme", "Partner", "ops@acme.example"), admin.getId());

        assertThat(created.name()).isEqualTo("Acme");
        assertThat(created.status()).isEqualTo(ClientStatus.ACTIVE);
        assertThat(created.createdBy()).isEqualTo(admin.getId());
        // A new client has no keys or grants yet, so the gateways have nothing to refresh.
        verifyNoInteractions(events);
    }

    @Test
    void listCapsThePageSizeAndUsesAStableOrder() {
        when(clients.findAll(any(Pageable.class))).thenAnswer(call -> new PageImpl<Client>(List.of(),
                call.getArgument(0), 0));

        PageResponse<ClientResponse> page = service.list(null, 0, 500);

        ArgumentCaptor<Pageable> request = ArgumentCaptor.forClass(Pageable.class);
        verify(clients).findAll(request.capture());
        assertThat(request.getValue().getPageSize()).isEqualTo(PageResponse.MAX_SIZE);
        assertThat(request.getValue().getSort().toString()).isEqualTo("name: ASC,id: ASC");
        assertThat(page.size()).isEqualTo(PageResponse.MAX_SIZE);
    }

    @Test
    void listCanFilterByStatus() {
        when(clients.findAllByStatus(any(), any())).thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 20), 0));

        service.list(ClientStatus.SUSPENDED, 0, 20);

        verify(clients).findAllByStatus(any(), any());
        verify(clients, never()).findAll(any(Pageable.class));
    }

    @Test
    void updateRequiresTheCurrentVersion() {
        Client client = TestEntities.withVersion(TestEntities.client("acme"), 5);
        when(clients.findById(client.getId())).thenReturn(Optional.of(client));

        assertThatThrownBy(() -> service.update(client.getId(), new ClientRequests.Update("New", null, null, 4L)))
                .isInstanceOf(ConflictException.class);
        assertThat(client.getName()).isEqualTo("acme");

        ClientResponse updated = service.update(client.getId(), new ClientRequests.Update("New", "d", null, 5L));
        assertThat(updated.name()).isEqualTo("New");
        assertThat(updated.description()).isEqualTo("d");
        verify(events).publishEvent(any(ConfigChange.class));
    }

    @Test
    void suspendAndActivateAreIdempotentAndAnnounced() {
        Client client = TestEntities.client("acme");
        when(clients.findById(client.getId())).thenReturn(Optional.of(client));

        assertThat(service.suspend(client.getId()).status()).isEqualTo(ClientStatus.SUSPENDED);
        assertThat(service.suspend(client.getId()).status()).isEqualTo(ClientStatus.SUSPENDED);
        assertThat(service.activate(client.getId()).status()).isEqualTo(ClientStatus.ACTIVE);

        ArgumentCaptor<ConfigChange> changes = ArgumentCaptor.forClass(ConfigChange.class);
        verify(events, times(3)).publishEvent(changes.capture());
        assertThat(changes.getAllValues()).extracting(ConfigChange::type).containsOnly(ConfigChangeType.CLIENT_CHANGED);
    }

    @Test
    void deleteAnnouncesEveryCascadedChange() {
        Client client = TestEntities.client("acme");
        when(clients.findById(client.getId())).thenReturn(Optional.of(client));

        service.delete(client.getId());

        verify(clients).delete(client);
        ArgumentCaptor<ConfigChange> changes = ArgumentCaptor.forClass(ConfigChange.class);
        verify(events, times(3)).publishEvent(changes.capture());
        assertThat(changes.getAllValues()).extracting(ConfigChange::type).containsExactly(
                ConfigChangeType.CLIENT_CHANGED, ConfigChangeType.ACCESS_CHANGED,
                ConfigChangeType.RATE_LIMITS_CHANGED);
    }

    @Test
    void unknownClientIs404() {
        UUID unknown = UUID.randomUUID();
        when(clients.findById(unknown)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.get(unknown))
                .isInstanceOf(ResourceNotFoundException.class).hasMessage("Client not found");
        assertThatThrownBy(() -> service.suspend(unknown)).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> service.delete(unknown)).isInstanceOf(ResourceNotFoundException.class);
        verifyNoInteractions(events);
    }
}
