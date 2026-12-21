package com.richasingh.apigateway.gateway.clientcontext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.common.model.ApiKeyStatus;
import com.richasingh.apigateway.common.model.ClientStatus;
import io.r2dbc.spi.Readable;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ClientContextRowMappingTest {

    @Test
    void mapsACredentialRow() {
        UUID keyId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        Instant expiresAt = Instant.parse("2027-01-01T00:00:00Z");
        Readable row = mock(Readable.class);
        when(row.get("api_key_id", UUID.class)).thenReturn(keyId);
        when(row.get("client_id", UUID.class)).thenReturn(clientId);
        when(row.get("key_status", String.class)).thenReturn("REVOKED");
        when(row.get("expires_at", Instant.class)).thenReturn(expiresAt);
        when(row.get("client_status", String.class)).thenReturn("SUSPENDED");

        ApiKeyCredential credential = ApiKeyCredentialRepository.toCredential(row);

        assertThat(credential).isEqualTo(new ApiKeyCredential(
                keyId, clientId, ApiKeyStatus.REVOKED, expiresAt, ClientStatus.SUSPENDED));
    }

    @Test
    void aKeyWithoutExpiryMapsToNullExpiry() {
        Readable row = mock(Readable.class);
        when(row.get("api_key_id", UUID.class)).thenReturn(UUID.randomUUID());
        when(row.get("client_id", UUID.class)).thenReturn(UUID.randomUUID());
        when(row.get("key_status", String.class)).thenReturn("ACTIVE");
        when(row.get("client_status", String.class)).thenReturn("ACTIVE");

        assertThat(ApiKeyCredentialRepository.toCredential(row).expiresAt()).isNull();
    }

    @Test
    void anUnknownStatusFailsInsteadOfBeingGuessed() {
        Readable row = mock(Readable.class);
        when(row.get("api_key_id", UUID.class)).thenReturn(UUID.randomUUID());
        when(row.get("client_id", UUID.class)).thenReturn(UUID.randomUUID());
        when(row.get("key_status", String.class)).thenReturn("DELETED");
        when(row.get("client_status", String.class)).thenReturn("ACTIVE");

        assertThatIllegalArgumentException().isThrownBy(() -> ApiKeyCredentialRepository.toCredential(row));
    }

    @Test
    void mapsAnAccessGrantRow() {
        UUID clientId = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        Readable row = mock(Readable.class);
        when(row.get("client_id", UUID.class)).thenReturn(clientId);
        when(row.get("service_id", UUID.class)).thenReturn(serviceId);

        assertThat(AccessGrantRepository.toGrant(row)).isEqualTo(new AccessGrant(clientId, serviceId));
    }
}
