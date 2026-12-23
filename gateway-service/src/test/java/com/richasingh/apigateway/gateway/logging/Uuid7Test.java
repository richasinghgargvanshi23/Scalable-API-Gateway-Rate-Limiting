package com.richasingh.apigateway.gateway.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class Uuid7Test {

    @Test
    void hasVersion7TheRfcVariantAndTheTimestamp() {
        long millis = 1_766_400_000_123L;
        UUID id = Uuid7.next(millis);

        assertThat(id.version()).isEqualTo(7);
        assertThat(id.variant()).isEqualTo(2);
        assertThat(Uuid7.unixMillisOf(id)).isEqualTo(millis);
        assertThat(Uuid7.isUuid7(id)).isTrue();
        assertThat(id.toString()).matches("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    }

    @Test
    void randomVersion4AndNullAreNotVersion7() {
        assertThat(Uuid7.isUuid7(UUID.randomUUID())).isFalse();
        assertThat(Uuid7.isUuid7(null)).isFalse();
        assertThat(Uuid7.isUuid7(UUID.nameUUIDFromBytes(new byte[] {1}))).isFalse();
    }

    @Test
    void idsOfLaterMillisecondsSortAfterEarlierOnes() {
        List<UUID> ids = List.of(Uuid7.next(1_000L), Uuid7.next(1_001L), Uuid7.next(2_000_000L));
        // PostgreSQL compares UUIDs as unsigned bytes; the timestamp is in the leading 48 bits.
        assertThat(ids.get(0).toString()).isLessThan(ids.get(1).toString());
        assertThat(ids.get(1).toString()).isLessThan(ids.get(2).toString());
    }

    @Test
    void manyIdsInTheSameMillisecondAreDistinct() {
        Set<UUID> ids = new HashSet<>();
        IntStream.range(0, 200_000).parallel().mapToObj(i -> Uuid7.next(42L)).toList().forEach(ids::add);
        assertThat(ids).hasSize(200_000);
    }
}
