package com.richasingh.apigateway.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.r2dbc.spi.Readable;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RateLimitPolicyRowMappingTest {

    @Test
    void mapsAServiceWidePolicyWithNullClient() {
        UUID id = UUID.randomUUID();
        UUID serviceId = UUID.randomUUID();
        Readable row = mock(Readable.class);
        when(row.get("id", UUID.class)).thenReturn(id);
        when(row.get("service_id", UUID.class)).thenReturn(serviceId);
        when(row.get("burst_capacity", Integer.class)).thenReturn(100);
        when(row.get("replenish_tokens", Integer.class)).thenReturn(10);
        when(row.get("replenish_period_seconds", Integer.class)).thenReturn(1);

        RateLimitPolicyRecord policy = RateLimitPolicyRepository.toPolicy(row);

        assertThat(policy).isEqualTo(new RateLimitPolicyRecord(id, null, serviceId, 100, 10, 1));
    }

    @Test
    void aStoredPolicyWithoutAnyScopeIsRejected() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new RateLimitPolicyRecord(UUID.randomUUID(), null, null, 1, 1, 1));
    }
}
