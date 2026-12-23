package com.richasingh.apigateway.admin.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;

class RateLimitManagementServiceTest {

    private final RateLimitConfigRepository policies = mock(RateLimitConfigRepository.class);
    private final ClientRepository clients = mock(ClientRepository.class);
    private final BackendServiceRepository services = mock(BackendServiceRepository.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final RateLimitManagementService service =
            new RateLimitManagementService(policies, clients, services, events);

    private final Client client = TestEntities.client("acme");
    private final BackendService backend = TestEntities.service("orders");

    @Test
    void aPolicyWithoutAnyScopeIsRejected() {
        assertThatThrownBy(() -> service.create(new RateLimitRequests.Create(null, null, 10, 5, 1, null)))
                .isInstanceOfSatisfying(FieldErrorException.class, ex -> {
                    assertThat(ex.getField()).isEqualTo("scope");
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                });
        verifyNoInteractions(policies);
    }

    @Test
    void createForAClientOnAServiceAnnouncesTheChange() {
        when(clients.findById(client.getId())).thenReturn(Optional.of(client));
        when(services.findById(backend.getId())).thenReturn(Optional.of(backend));
        when(policies.findByScope(client.getId(), backend.getId())).thenReturn(Optional.empty());
        when(policies.saveAndFlush(any())).thenAnswer(call -> TestEntities.withId(call.getArgument(0)));

        RateLimitResponse created = service.create(
                new RateLimitRequests.Create(client.getId(), backend.getId(), 20, 10, 1, null));

        assertThat(created.clientId()).isEqualTo(client.getId());
        assertThat(created.serviceId()).isEqualTo(backend.getId());
        assertThat(created.burstCapacity()).isEqualTo(20);
        assertThat(created.enabled()).isTrue();
        ArgumentCaptor<ConfigChange> change = ArgumentCaptor.forClass(ConfigChange.class);
        verify(events).publishEvent(change.capture());
        assertThat(change.getValue().type()).isEqualTo(ConfigChangeType.RATE_LIMITS_CHANGED);
    }

    @Test
    void aServiceOnlyPolicyMayBeCreatedDisabled() {
        when(services.findById(backend.getId())).thenReturn(Optional.of(backend));
        when(policies.findByScope(null, backend.getId())).thenReturn(Optional.empty());
        when(policies.saveAndFlush(any())).thenAnswer(call -> TestEntities.withId(call.getArgument(0)));

        RateLimitResponse created = service.create(
                new RateLimitRequests.Create(null, backend.getId(), 100, 50, 60, false));

        assertThat(created.clientId()).isNull();
        assertThat(created.enabled()).isFalse();
        verifyNoInteractions(clients);
    }

    @Test
    void referencedResourcesMustExist() {
        when(clients.findById(client.getId())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.create(new RateLimitRequests.Create(client.getId(), null, 10, 5, 1, null)))
                .isInstanceOfSatisfying(FieldErrorException.class, ex -> {
                    assertThat(ex.getField()).isEqualTo("clientId");
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT);
                });

        when(services.findById(backend.getId())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.create(new RateLimitRequests.Create(null, backend.getId(), 10, 5, 1, null)))
                .isInstanceOfSatisfying(FieldErrorException.class,
                        ex -> assertThat(ex.getField()).isEqualTo("serviceId"));
        verify(policies, never()).saveAndFlush(any());
    }

    @Test
    void aSecondPolicyForTheSameScopeIsAConflict() {
        when(clients.findById(client.getId())).thenReturn(Optional.of(client));
        when(policies.findByScope(client.getId(), null))
                .thenReturn(Optional.of(new RateLimitConfig(client, null, 10, 5, 1)));

        assertThatThrownBy(() -> service.create(new RateLimitRequests.Create(client.getId(), null, 10, 5, 1, null)))
                .isInstanceOf(ConflictException.class);
        verify(policies, never()).saveAndFlush(any());
    }

    @Test
    void updateChecksTheVersionAndReplacesLimits() {
        RateLimitConfig policy = TestEntities.withVersion(
                TestEntities.withId(new RateLimitConfig(client, null, 10, 5, 1)), 2);
        when(policies.findById(policy.getId())).thenReturn(Optional.of(policy));

        assertThatThrownBy(() -> service.update(policy.getId(), new RateLimitRequests.Update(50, 25, 10, true, 1L)))
                .isInstanceOf(ConflictException.class);
        assertThat(policy.getBurstCapacity()).isEqualTo(10);

        RateLimitResponse updated = service.update(policy.getId(),
                new RateLimitRequests.Update(50, 25, 10, false, 2L));
        assertThat(updated.burstCapacity()).isEqualTo(50);
        assertThat(updated.replenishTokens()).isEqualTo(25);
        assertThat(updated.replenishPeriodSeconds()).isEqualTo(10);
        assertThat(updated.enabled()).isFalse();
        verify(events).publishEvent(any(ConfigChange.class));
    }

    @Test
    void listUsesTheQueryMatchingTheFilters() {
        Page<RateLimitConfig> empty = new PageImpl<>(List.of());
        when(policies.findAll(any(Pageable.class))).thenReturn(empty);
        when(policies.findAllByClient_Id(any(), any())).thenReturn(empty);
        when(policies.findAllByService_Id(any(), any())).thenReturn(empty);
        when(policies.findAllByClient_IdAndService_Id(any(), any(), any())).thenReturn(empty);

        service.list(null, null, 0, 20);
        service.list(client.getId(), null, 0, 20);
        service.list(null, backend.getId(), 0, 20);
        service.list(client.getId(), backend.getId(), 0, 20);

        verify(policies).findAll(any(Pageable.class));
        verify(policies).findAllByClient_Id(any(), any());
        verify(policies).findAllByService_Id(any(), any());
        verify(policies).findAllByClient_IdAndService_Id(any(), any(), any());
    }

    @Test
    void deleteAnnouncesTheScopeOfTheRemovedPolicy() {
        RateLimitConfig policy = TestEntities.withId(new RateLimitConfig(null, backend, 10, 5, 1));
        when(policies.findById(policy.getId())).thenReturn(Optional.of(policy));

        service.delete(policy.getId());

        verify(policies).delete(policy);
        ArgumentCaptor<ConfigChange> change = ArgumentCaptor.forClass(ConfigChange.class);
        verify(events).publishEvent(change.capture());
        assertThat(change.getValue().serviceId()).isEqualTo(backend.getId());
        assertThat(change.getValue().clientId()).isNull();
    }

    @Test
    void unknownPolicyIs404() {
        RateLimitConfig ghost = TestEntities.withId(new RateLimitConfig(client, null, 10, 5, 1));
        when(policies.findById(ghost.getId())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.get(ghost.getId()))
                .isInstanceOf(ResourceNotFoundException.class).hasMessage("Rate-limit policy not found");
    }
}
