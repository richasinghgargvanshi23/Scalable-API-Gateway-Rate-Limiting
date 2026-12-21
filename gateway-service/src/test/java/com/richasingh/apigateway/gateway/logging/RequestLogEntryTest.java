package com.richasingh.apigateway.gateway.logging;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import com.richasingh.apigateway.common.model.RequestOutcome;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@link RequestLogEntry} rejects values the {@code request_logs} CHECK constraints would reject, so a bad row
 * is caught when it is created instead of failing a whole batch insert later.
 */
class RequestLogEntryTest {

    private static RequestLogEntry entry(String path, int statusCode, int latencyMs) {
        return new RequestLogEntry(UUID.randomUUID(), null, null, null, null, "GET", path, statusCode,
                RequestOutcome.SUCCESS, latencyMs, false, null, "gateway-1", Instant.now());
    }

    @Test
    void acceptsBoundaryValues() {
        assertThatCode(() -> entry("/", 100, 0)).doesNotThrowAnyException();
        assertThatCode(() -> entry("/" + "a".repeat(RequestLogEntry.MAX_PATH_LENGTH - 1), 599, 0))
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(ints = {99, 600, 0, -1})
    void rejectsInvalidStatusCodes(int statusCode) {
        assertThatIllegalArgumentException().isThrownBy(() -> entry("/", statusCode, 0));
    }

    @Test
    void rejectsEmptyOrOverlongPaths() {
        assertThatIllegalArgumentException().isThrownBy(() -> entry("", 200, 0));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> entry("/" + "a".repeat(RequestLogEntry.MAX_PATH_LENGTH), 200, 0));
    }

    @Test
    void rejectsNegativeLatency() {
        assertThatIllegalArgumentException().isThrownBy(() -> entry("/", 200, -1));
    }

    @Test
    void requiresTheMandatoryFields() {
        assertThatNullPointerException().isThrownBy(() -> new RequestLogEntry(null, null, null, null, null,
                "GET", "/", 200, RequestOutcome.SUCCESS, 0, false, null, "gateway-1", Instant.now()));
        assertThatNullPointerException().isThrownBy(() -> new RequestLogEntry(UUID.randomUUID(), null, null,
                null, null, "GET", "/", 200, null, 0, false, null, "gateway-1", Instant.now()));
    }
}
