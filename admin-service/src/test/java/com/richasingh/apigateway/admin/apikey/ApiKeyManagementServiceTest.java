package com.richasingh.apigateway.admin.apikey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.admin.client.Client;
import com.richasingh.apigateway.admin.client.ClientRepository;
import com.richasingh.apigateway.admin.event.ConfigChange;
import com.richasingh.apigateway.admin.shared.web.ConflictException;
import com.richasingh.apigateway.admin.shared.web.FieldErrorException;
import com.richasingh.apigateway.admin.shared.web.ResourceNotFoundException;
import com.richasingh.apigateway.admin.support.TestEntities;
import com.richasingh.apigateway.admin.support.TestSecrets;
import com.richasingh.apigateway.common.apikey.ApiKeyGenerator;
import com.richasingh.apigateway.common.apikey.ApiKeyHasher;
import com.richasingh.apigateway.common.event.ConfigChangeType;
import com.richasingh.apigateway.common.model.ApiKeyStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

class ApiKeyManagementServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    private final ApiKeyRepository apiKeys = mock(ApiKeyRepository.class);
    private final ClientRepository clients = mock(ClientRepository.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final ApiKeyHasher hasher =
            new ApiKeyHasher(Base64.getDecoder().decode(TestSecrets.apiKeyPepper()));
    private final ApiKeyManagementService service = new ApiKeyManagementService(apiKeys, clients,
            new ApiKeyGenerator(), hasher, events, Clock.fixed(NOW, ZoneOffset.UTC));

    private final Client client = TestEntities.client("acme");

    @Test
    void createReturnsThePlaintextOnceAndStoresOnlyItsHmacAndPrefix() {
        when(clients.findById(client.getId())).thenReturn(Optional.of(client));
        when(apiKeys.saveAndFlush(any())).thenAnswer(call -> TestEntities.withId(call.getArgument(0)));

        CreatedApiKeyResponse created = service.create(client.getId(), new ApiKeyRequests.Create("ci", null));

        ArgumentCaptor<ApiKey> saved = ArgumentCaptor.forClass(ApiKey.class);
        verify(apiKeys).saveAndFlush(saved.capture());
        assertThat(ApiKeyGenerator.isWellFormed(created.apiKey())).isTrue();
        assertThat(saved.getValue().getKeyHash()).isEqualTo(hasher.hash(created.apiKey()))
                .doesNotContain(created.apiKey());
        assertThat(saved.getValue().getKeyPrefix()).isEqualTo(created.apiKey().substring(0, 12));
        assertThat(created.keyPrefix()).isEqualTo(saved.getValue().getKeyPrefix());
        assertThat(created.toString()).doesNotContain(created.apiKey());
        // Issuing a key changes nothing the gateways have cached: no event.
        verifyNoInteractions(events);
    }

    @Test
    void twoKeysAreNeverTheSame() {
        when(clients.findById(client.getId())).thenReturn(Optional.of(client));
        when(apiKeys.saveAndFlush(any())).thenAnswer(call -> TestEntities.withId(call.getArgument(0)));

        String first = service.create(client.getId(), new ApiKeyRequests.Create("a", null)).apiKey();
        String second = service.create(client.getId(), new ApiKeyRequests.Create("b", null)).apiKey();

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void createForAnUnknownClientIs404AndNothingIsGenerated() {
        UUID unknown = UUID.randomUUID();
        when(clients.findById(unknown)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.create(unknown, new ApiKeyRequests.Create("ci", null)))
                .isInstanceOf(ResourceNotFoundException.class).hasMessage("Client not found");
        verify(apiKeys, never()).saveAndFlush(any());
    }

    @Test
    void anExpiryLessThanOneMinuteAheadIsRejected() {
        when(clients.findById(client.getId())).thenReturn(Optional.of(client));

        assertThatThrownBy(() -> service.create(client.getId(),
                new ApiKeyRequests.Create("ci", NOW.plus(Duration.ofSeconds(59)))))
                .isInstanceOfSatisfying(FieldErrorException.class,
                        ex -> assertThat(ex.getField()).isEqualTo("expiresAt"));
        assertThatThrownBy(() -> service.create(client.getId(), new ApiKeyRequests.Create("ci", NOW.minusSeconds(1))))
                .isInstanceOf(FieldErrorException.class);
        verify(apiKeys, never()).saveAndFlush(any());
    }

    @Test
    void anExpiryExactlyOneMinuteAheadIsAccepted() {
        when(clients.findById(client.getId())).thenReturn(Optional.of(client));
        when(apiKeys.saveAndFlush(any())).thenAnswer(call -> TestEntities.withId(call.getArgument(0)));

        CreatedApiKeyResponse created = service.create(client.getId(),
                new ApiKeyRequests.Create("ci", NOW.plus(Duration.ofMinutes(1))));

        assertThat(created.expiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(1)));
    }

    @Test
    void revokeMarksTheKeyAndAnnouncesItsHash() {
        ApiKey key = TestEntities.withId(new ApiKey(client, "ci", "agw_abcdefgh", "f".repeat(64), null));
        when(apiKeys.findByIdAndClient_Id(key.getId(), client.getId())).thenReturn(Optional.of(key));

        ApiKeyResponse response = service.revoke(client.getId(), key.getId());

        assertThat(response.status()).isEqualTo(ApiKeyStatus.REVOKED);
        assertThat(response.revokedAt()).isEqualTo(NOW);
        ArgumentCaptor<ConfigChange> change = ArgumentCaptor.forClass(ConfigChange.class);
        verify(events).publishEvent(change.capture());
        assertThat(change.getValue().type()).isEqualTo(ConfigChangeType.API_KEY_REVOKED);
        assertThat(change.getValue().apiKeyHash()).isEqualTo("f".repeat(64));
        assertThat(change.getValue().apiKeyId()).isEqualTo(key.getId());
    }

    @Test
    void revokingTwiceIsAConflict() {
        ApiKey key = TestEntities.withId(new ApiKey(client, "ci", "agw_abcdefgh", "f".repeat(64), null));
        key.revoke(NOW.minusSeconds(60));
        when(apiKeys.findByIdAndClient_Id(key.getId(), client.getId())).thenReturn(Optional.of(key));

        assertThatThrownBy(() -> service.revoke(client.getId(), key.getId())).isInstanceOf(ConflictException.class);
        verifyNoInteractions(events);
    }

    @Test
    void aKeyOfAnotherClientIsNotFound() {
        UUID otherClient = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();
        when(apiKeys.findByIdAndClient_Id(keyId, otherClient)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.get(otherClient, keyId))
                .isInstanceOf(ResourceNotFoundException.class).hasMessage("API key not found");
        assertThatThrownBy(() -> service.revoke(otherClient, keyId)).isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void listingKeysOfAnUnknownClientIs404() {
        UUID unknown = UUID.randomUUID();
        when(clients.existsById(unknown)).thenReturn(false);

        assertThatThrownBy(() -> service.list(unknown)).isInstanceOf(ResourceNotFoundException.class);
    }
}
