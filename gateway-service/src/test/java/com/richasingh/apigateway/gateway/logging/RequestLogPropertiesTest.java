package com.richasingh.apigateway.gateway.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class RequestLogPropertiesTest {

    static RequestLogProperties properties(int capacity, int batch, Duration flush, Duration initial,
            Duration max, Duration shutdown) {
        return new RequestLogProperties(true, "gw-test", capacity, batch, flush, Duration.ofSeconds(2), initial, max,
                shutdown);
    }

    @Test
    void acceptsTheDefaultsAndDerivesTheInstanceFromTheHostName() {
        RequestLogProperties defaults = new RequestLogProperties(true, "", 10_000, 500, Duration.ofSeconds(1),
                Duration.ofSeconds(10), Duration.ofSeconds(1), Duration.ofSeconds(30), Duration.ofSeconds(10));

        assertThat(defaults.instanceId()).isNotBlank().hasSizeLessThanOrEqualTo(RequestLogEntry.MAX_NAME_LENGTH);
    }

    @Test
    void longInstanceIdsAreCutToTheColumnLength() {
        RequestLogProperties properties = new RequestLogProperties(true, " " + "g".repeat(100) + " ", 10, 5,
                Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1),
                Duration.ofSeconds(1));

        assertThat(properties.instanceId()).isEqualTo("g".repeat(RequestLogEntry.MAX_NAME_LENGTH));
    }

    @Test
    void rejectsInvalidSizes() {
        Duration s = Duration.ofSeconds(1);
        assertThatIllegalArgumentException().isThrownBy(() -> properties(0, 1, s, s, s, s));
        assertThatIllegalArgumentException().isThrownBy(() -> properties(2_000_000, 1, s, s, s, s));
        assertThatIllegalArgumentException().isThrownBy(() -> properties(100, 0, s, s, s, s));
        assertThatIllegalArgumentException().isThrownBy(() -> properties(100, 101, s, s, s, s));
        assertThatIllegalArgumentException().isThrownBy(() -> properties(100_000, 5_001, s, s, s, s));
    }

    @Test
    void rejectsInvalidDurations() {
        Duration s = Duration.ofSeconds(1);
        assertThatIllegalArgumentException().isThrownBy(() -> properties(10, 5, Duration.ZERO, s, s, s));
        assertThatIllegalArgumentException().isThrownBy(() -> properties(10, 5, s, Duration.ofMillis(-1), s, s));
        assertThatIllegalArgumentException().isThrownBy(() -> properties(10, 5, s, s, s, Duration.ZERO));
        // The maximum backoff cannot be shorter than the first one.
        assertThatIllegalArgumentException()
                .isThrownBy(() -> properties(10, 5, s, Duration.ofSeconds(2), Duration.ofSeconds(1), s));
    }
}
