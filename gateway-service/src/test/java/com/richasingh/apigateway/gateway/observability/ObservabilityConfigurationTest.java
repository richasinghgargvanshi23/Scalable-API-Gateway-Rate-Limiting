package com.richasingh.apigateway.gateway.observability;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class ObservabilityConfigurationTest {

    private final ObservabilityConfiguration configuration = new ObservabilityConfiguration();

    @Test
    void addressAndPortLabelsAreRemovedFromEveryMeter() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        registry.config().meterFilter(configuration.addressLabelRemoval());

        Counter counter = Counter.builder("lettuce.command.completion").tag("command", "GET")
                .tag("remote", "/10.0.0.5:6379").tag("local", "/10.0.0.9:51234")
                .tag("net.sock.peer.addr", "redis.internal").tag("net.sock.peer.port", "6379")
                .tag("server.address", "redis.internal").register(registry);

        assertThat(counter.getId().getTags()).containsExactly(Tag.of("command", "GET"));
        Counter untouched = Counter.builder("other").tag("result", "success").register(registry);
        assertThat(untouched.getId().getTags()).containsExactly(Tag.of("result", "success"));
    }

    @Test
    void gatewayMetersAcceptAtMostTheRouteLabelCap() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        registry.config().meterFilter(configuration.gatewayRouteLabelLimit());

        for (int i = 0; i < ObservabilityConfiguration.MAX_ROUTE_LABEL_VALUES + 50; i++) {
            registry.counter("gateway.requests.rate_limit_degraded", "route", "route-" + i).increment();
        }

        assertThat(registry.find("gateway.requests.rate_limit_degraded").counters())
                .hasSize(ObservabilityConfiguration.MAX_ROUTE_LABEL_VALUES);
    }
}
