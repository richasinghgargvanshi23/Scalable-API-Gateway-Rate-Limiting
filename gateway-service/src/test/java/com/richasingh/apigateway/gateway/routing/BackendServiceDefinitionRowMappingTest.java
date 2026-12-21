package com.richasingh.apigateway.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.common.model.RateLimitFailMode;
import io.r2dbc.spi.Readable;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class BackendServiceDefinitionRowMappingTest {

    @Test
    void mapsAServiceRow() {
        UUID id = UUID.randomUUID();
        Readable row = mock(Readable.class);
        when(row.get("id", UUID.class)).thenReturn(id);
        when(row.get("route_id", String.class)).thenReturn("orders");
        when(row.get("path_prefix", String.class)).thenReturn("/api/orders");
        when(row.get("target_uri", String.class)).thenReturn("http://orders:8080");
        when(row.get("strip_prefix", Short.class)).thenReturn((short) 1);
        when(row.get("connect_timeout_ms", Integer.class)).thenReturn(2_000);
        when(row.get("response_timeout_ms", Integer.class)).thenReturn(5_000);
        when(row.get("retry_enabled", Boolean.class)).thenReturn(false);
        when(row.get("rate_limit_fail_mode", String.class)).thenReturn("CLOSED");

        BackendServiceDefinition definition = BackendServiceDefinitionRepository.toDefinition(row);

        assertThat(definition).isEqualTo(new BackendServiceDefinition(id, "orders", "/api/orders",
                "http://orders:8080", 1, 2_000, 5_000, false, RateLimitFailMode.CLOSED));
    }
}
