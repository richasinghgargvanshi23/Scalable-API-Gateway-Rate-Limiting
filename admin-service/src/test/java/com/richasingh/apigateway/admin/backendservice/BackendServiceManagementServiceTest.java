package com.richasingh.apigateway.admin.backendservice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.admin.event.ConfigChange;
import com.richasingh.apigateway.admin.shared.web.ConflictException;
import com.richasingh.apigateway.admin.shared.web.FieldErrorException;
import com.richasingh.apigateway.admin.shared.web.ResourceNotFoundException;
import com.richasingh.apigateway.admin.support.TestEntities;
import com.richasingh.apigateway.common.event.ConfigChangeType;
import com.richasingh.apigateway.common.model.RateLimitFailMode;
import com.richasingh.apigateway.common.ssrf.CidrBlock;
import com.richasingh.apigateway.common.ssrf.SsrfSettings;
import com.richasingh.apigateway.common.ssrf.UrlSafetyPolicy;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionOperations;

/** Uses the real {@link UrlSafetyPolicy} with a fake DNS, so the SSRF decision is exercised end to end. */
class BackendServiceManagementServiceTest {

    private static final Map<String, String> DNS = Map.of(
            "orders.example", "203.0.113.10",
            "internal.example", "10.0.0.5",
            "allowed.example", "10.20.0.7");

    private final BackendServiceRepository repository = mock(BackendServiceRepository.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final UrlSafetyPolicy policy = new UrlSafetyPolicy(
            new SsrfSettings(false, Set.of(443, 8443), List.of(CidrBlock.parse("10.20.0.0/16"))),
            host -> {
                String address = DNS.get(host);
                if (address == null) {
                    throw new UnknownHostException(host);
                }
                return List.of(InetAddress.getByName(address));
            });
    private final TransactionOperations transactions = mock(TransactionOperations.class);
    private final BackendServiceManagementService service =
            new BackendServiceManagementService(repository, policy, events, transactions);

    @BeforeEach
    void runTransactionCallbacksDirectly() {
        when(transactions.execute(any())).thenAnswer(call ->
                TransactionOperations.withoutTransaction().execute(call.getArgument(0)));
    }

    @Test
    void createAppliesDefaultsAndAnnouncesTheRouteChange() {
        when(repository.saveAndFlush(any())).thenAnswer(call -> TestEntities.withId(call.getArgument(0)));

        BackendServiceResponse created = service.create(create("https://orders.example"));

        assertThat(created.stripPrefix()).isZero();
        assertThat(created.connectTimeoutMs()).isEqualTo(BackendService.DEFAULT_CONNECT_TIMEOUT_MS);
        assertThat(created.responseTimeoutMs()).isEqualTo(BackendService.DEFAULT_RESPONSE_TIMEOUT_MS);
        assertThat(created.retryEnabled()).isTrue();
        assertThat(created.rateLimitFailMode()).isEqualTo(RateLimitFailMode.OPEN);
        assertThat(created.enabled()).isTrue();
        ArgumentCaptor<ConfigChange> change = ArgumentCaptor.forClass(ConfigChange.class);
        verify(events).publishEvent(change.capture());
        assertThat(change.getValue().type()).isEqualTo(ConfigChangeType.ROUTES_CHANGED);
        assertThat(change.getValue().serviceId()).isEqualTo(created.id());
    }

    @Test
    void explicitSettingsAreKept() {
        when(repository.saveAndFlush(any())).thenAnswer(call -> TestEntities.withId(call.getArgument(0)));

        BackendServiceResponse created = service.create(new BackendServiceRequests.Create("Orders", "orders",
                "/api/orders", "https://orders.example:8443", 2, 1000, 9000, false, RateLimitFailMode.CLOSED,
                false));

        assertThat(created.stripPrefix()).isEqualTo(2);
        assertThat(created.connectTimeoutMs()).isEqualTo(1000);
        assertThat(created.responseTimeoutMs()).isEqualTo(9000);
        assertThat(created.retryEnabled()).isFalse();
        assertThat(created.rateLimitFailMode()).isEqualTo(RateLimitFailMode.CLOSED);
        assertThat(created.enabled()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "http://orders.example",            // http not allowed in this configuration
        "https://orders.example:9000",      // port not allowed
        "https://internal.example",         // private address outside the allowlist
        "https://127.0.0.1",                // loopback: always blocked
        "https://169.254.169.254",          // cloud metadata: always blocked
        "https://localhost",                // blocked name
        "https://unknown.example",          // does not resolve
        "https://user:pw@orders.example",   // credentials in the URL
        "https://orders.example/admin"})    // a path is not allowed
    void unsafeTargetsAreRejectedOnTheTargetUriFieldAndNothingIsSaved(String targetUri) {
        assertThatThrownBy(() -> service.create(create(targetUri)))
                .isInstanceOfSatisfying(FieldErrorException.class, ex -> {
                    assertThat(ex.getField()).isEqualTo("targetUri");
                    assertThat(ex.getMessage()).doesNotContain(targetUri);
                });
        verify(repository, never()).saveAndFlush(any());
        verifyNoInteractions(events);
        // The DNS-based check runs before any transaction (and so before any pooled connection) is taken.
        verifyNoInteractions(transactions);
    }

    @Test
    void anAllowlistedPrivateRangeIsAccepted() {
        when(repository.saveAndFlush(any())).thenAnswer(call -> TestEntities.withId(call.getArgument(0)));

        assertThat(service.create(create("https://allowed.example")).targetUri()).isEqualTo("https://allowed.example");
    }

    @Test
    void updateRechecksTheTargetEvenWhenItIsUnchanged() {
        BackendService existing = TestEntities.withVersion(
                TestEntities.withId(new BackendService("Old", "legacy", "/api/legacy", "https://internal.example")),
                3);
        when(repository.findById(existing.getId())).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> service.update(existing.getId(), update("https://internal.example", 3)))
                .isInstanceOf(FieldErrorException.class);
        verifyNoInteractions(events);
    }

    @Test
    void updateReplacesTheSettingsAndKeepsTheRouteId() {
        BackendService existing = TestEntities.withVersion(TestEntities.service("orders"), 3);
        when(repository.findById(existing.getId())).thenReturn(Optional.of(existing));

        BackendServiceResponse updated = service.update(existing.getId(), update("https://orders.example:8443", 3));

        assertThat(updated.name()).isEqualTo("Orders v2");
        assertThat(updated.pathPrefix()).isEqualTo("/api/orders-v2");
        assertThat(updated.routeId()).isEqualTo("orders");
        assertThat(updated.enabled()).isFalse();
        verify(repository).flush();
        verify(events).publishEvent(any(ConfigChange.class));
    }

    @Test
    void aStaleVersionIsAConflict() {
        BackendService existing = TestEntities.withVersion(TestEntities.service("orders"), 4);
        when(repository.findById(existing.getId())).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> service.update(existing.getId(), update("https://orders.example", 3)))
                .isInstanceOf(ConflictException.class);
        assertThat(existing.getName()).isEqualTo("orders service");
        verifyNoInteractions(events);
    }

    @Test
    void deleteAnnouncesRoutesAccessAndRateLimitChanges() {
        BackendService existing = TestEntities.service("orders");
        when(repository.findById(existing.getId())).thenReturn(Optional.of(existing));

        service.delete(existing.getId());

        verify(repository).delete(existing);
        ArgumentCaptor<ConfigChange> changes = ArgumentCaptor.forClass(ConfigChange.class);
        verify(events, times(3)).publishEvent(changes.capture());
        assertThat(changes.getAllValues()).extracting(ConfigChange::type).containsExactly(
                ConfigChangeType.ROUTES_CHANGED, ConfigChangeType.ACCESS_CHANGED, ConfigChangeType.RATE_LIMITS_CHANGED);
    }

    @Test
    void unknownServiceIs404() {
        BackendService unknown = TestEntities.service("ghost");
        when(repository.findById(unknown.getId())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.get(unknown.getId()))
                .isInstanceOf(ResourceNotFoundException.class).hasMessage("Backend service not found");
        assertThatThrownBy(() -> service.delete(unknown.getId())).isInstanceOf(ResourceNotFoundException.class);
    }

    private static BackendServiceRequests.Create create(String targetUri) {
        return new BackendServiceRequests.Create("Orders", "orders", "/api/orders", targetUri, null, null, null,
                null, null, null);
    }

    private static BackendServiceRequests.Update update(String targetUri, long version) {
        return new BackendServiceRequests.Update("Orders v2", "/api/orders-v2", targetUri, 1, 1500, 6000, true,
                RateLimitFailMode.CLOSED, false, version);
    }
}
