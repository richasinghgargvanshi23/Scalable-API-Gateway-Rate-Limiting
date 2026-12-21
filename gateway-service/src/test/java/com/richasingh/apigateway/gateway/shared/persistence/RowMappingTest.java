package com.richasingh.apigateway.gateway.shared.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.r2dbc.spi.Readable;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RowMappingTest {

    @Test
    void requiredReturnsPresentValues() {
        Readable row = mock(Readable.class);
        UUID id = UUID.randomUUID();
        when(row.get("id", UUID.class)).thenReturn(id);
        when(row.get("strip_prefix", Short.class)).thenReturn((short) 2);
        when(row.get("enabled", Boolean.class)).thenReturn(true);

        assertThat(R2dbcRows.required(row, "id", UUID.class)).isEqualTo(id);
        assertThat(R2dbcRows.requiredSmallInt(row, "strip_prefix")).isEqualTo(2);
        assertThat(R2dbcRows.requiredBoolean(row, "enabled")).isTrue();
    }

    @Test
    void requiredFailsLoudlyOnUnexpectedNull() {
        Readable row = mock(Readable.class);

        assertThatIllegalStateException()
                .isThrownBy(() -> R2dbcRows.requiredInt(row, "burst_capacity"))
                .withMessageContaining("burst_capacity");
    }
}
