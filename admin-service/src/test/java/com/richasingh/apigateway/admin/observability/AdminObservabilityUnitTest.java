package com.richasingh.apigateway.admin.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.richasingh.apigateway.admin.support.TestSecrets;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class AdminObservabilityUnitTest {

    @Test
    void theManagementTokenMustBeStrongAndIsNeverPrinted() {
        String token = TestSecrets.managementToken();
        AdminManagementProperties properties = new AdminManagementProperties(token);
        assertThat(properties.managementToken().matches(token)).isTrue();
        assertThat(properties.managementToken().matches(TestSecrets.managementToken())).isFalse();
        assertThat(properties.toString()).doesNotContain(token);

        String weak = TestSecrets.jwtSecretOfBytes(31);
        for (String invalid : new String[] {null, "", weak, "not base64!"}) {
            assertThatThrownBy(() -> new AdminManagementProperties(invalid))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(AdminManagementProperties.SETTING);
        }
        assertThatThrownBy(() -> new AdminManagementProperties(weak)).message().doesNotContain(weak);
    }

    @Test
    void loginAttemptsHaveOneSeriesPerFixedResult() {
        LoginMetrics metrics = new LoginMetrics();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        metrics.bindTo(registry);

        metrics.record(LoginMetrics.Result.SUCCESS);
        metrics.record(LoginMetrics.Result.INVALID_CREDENTIALS);
        metrics.record(LoginMetrics.Result.INVALID_CREDENTIALS);

        assertThat(registry.find(LoginMetrics.LOGIN_ATTEMPTS).functionCounters())
                .extracting(counter -> counter.getId().getTag("result"))
                .containsExactlyInAnyOrder("success", "invalid_credentials", "locked", "throttled", "capacity",
                        "unavailable", "rejected");
        FunctionCounter invalid = registry.get(LoginMetrics.LOGIN_ATTEMPTS).tag("result", "invalid_credentials")
                .functionCounter();
        assertThat(invalid.count()).isEqualTo(2);
        assertThat(invalid.getId().getTags()).containsExactly(Tag.of("result", "invalid_credentials"));
    }

    @Test
    void addressAndPortLabelsAreRemoved() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        registry.config().meterFilter(new AdminObservabilityConfiguration().addressLabelRemoval());

        Counter counter = Counter.builder("lettuce.command.completion").tag("command", "GET")
                .tag("remote", "/10.0.0.5:6379").tag("net.sock.peer.addr", "redis.internal")
                .tag("net.sock.peer.port", "6379").register(registry);

        assertThat(counter.getId().getTags()).containsExactly(Tag.of("command", "GET"));
    }
}
