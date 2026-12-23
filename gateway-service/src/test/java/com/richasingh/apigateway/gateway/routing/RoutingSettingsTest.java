package com.richasingh.apigateway.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.richasingh.apigateway.common.ssrf.UnsafeUrlException.Reason;
import com.richasingh.apigateway.gateway.ssrf.BlockedDestinationException;
import com.richasingh.apigateway.gateway.ssrf.GatewaySsrfProperties;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** Binding and validation of the gateway's routing, resilience and SSRF settings. */
class RoutingSettingsTest {

    private static <T> T bind(String prefix, Class<T> type, Map<String, String> values) {
        return new Binder(new MapConfigurationPropertySource(values)).bindOrCreate(prefix, type);
    }

    @Test
    void routingDefaults() {
        GatewayRoutingProperties routing = bind("gateway.routing", GatewayRoutingProperties.class, Map.of());

        assertThat(routing.refreshInterval()).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void aRefreshIntervalBelowOneSecondStopsStartup() {
        assertThatThrownBy(() -> bind("gateway.routing", GatewayRoutingProperties.class,
                Map.of("gateway.routing.refresh-interval", "100ms"))).isInstanceOf(BindException.class);
    }

    @Test
    void resilienceDefaultsMatchTheArchitecture() {
        GatewayResilienceProperties resilience = bind("gateway.resilience", GatewayResilienceProperties.class,
                Map.of());

        assertThat(resilience.circuitBreaker().enabled()).isTrue();
        assertThat(resilience.circuitBreaker().failureRateThreshold()).isEqualTo(50f);
        assertThat(resilience.circuitBreaker().slidingWindowSize()).isEqualTo(20);
        assertThat(resilience.circuitBreaker().waitDurationInOpenState()).isEqualTo(Duration.ofSeconds(30));
        assertThat(resilience.retry().retries()).isEqualTo(1);
    }

    @Test
    void invalidResilienceSettingsStopStartup() {
        assertThatThrownBy(() -> bind("gateway.resilience", GatewayResilienceProperties.class,
                Map.of("gateway.resilience.retry.retries", "5"))).isInstanceOf(BindException.class);
        assertThatThrownBy(() -> bind("gateway.resilience", GatewayResilienceProperties.class,
                Map.of("gateway.resilience.circuit-breaker.failure-rate-threshold", "0")))
                .isInstanceOf(BindException.class);
    }

    @Test
    void ssrfDefaultsAreStrictAndLoopbackIsOptIn() {
        GatewaySsrfProperties ssrf = bind("apigw.ssrf", GatewaySsrfProperties.class, Map.of());

        assertThat(ssrf.allowHttp()).isFalse();
        assertThat(ssrf.allowLoopback()).isFalse();
        assertThat(ssrf.toSettings().allowedCidrs()).isEmpty();
        assertThat(bind("apigw.ssrf", GatewaySsrfProperties.class, Map.of(
                "apigw.ssrf.allow-loopback", "true",
                "apigw.ssrf.allowed-cidrs", "10.20.0.0/16, ")).toSettings())
                .satisfies(settings -> {
                    assertThat(settings.allowLoopback()).isTrue();
                    assertThat(settings.allowedCidrs()).hasSize(1);
                });
    }

    @Test
    void aMalformedCidrStopsStartup() {
        assertThatThrownBy(() -> bind("apigw.ssrf", GatewaySsrfProperties.class,
                Map.of("apigw.ssrf.allowed-cidrs", "10.20.0.1/16")))
                .isInstanceOf(BindException.class)
                .hasStackTraceContaining("Invalid apigw.ssrf settings");
    }

    @Test
    void ssrfRefusalsAreIgnoredByTheCircuitBreaker() {
        assertThat(RoutingConfiguration.isSsrfRefusal(
                new RuntimeException(new BlockedDestinationException(Reason.BLOCKED_ADDRESS)))).isTrue();
        assertThat(RoutingConfiguration.isSsrfRefusal(new java.net.ConnectException("refused"))).isFalse();
    }

    @Test
    void theCircuitBreakerIgnoresSsrfRefusalsAndFullBulkheadsButNotBackendFailures() {
        io.github.resilience4j.bulkhead.BulkheadFullException full = io.github.resilience4j.bulkhead
                .BulkheadFullException.createBulkheadFullException(
                        io.github.resilience4j.bulkhead.Bulkhead.ofDefaults("orders"));
        assertThat(RoutingConfiguration.isIgnoredFailure(full)).isTrue();
        assertThat(RoutingConfiguration.isIgnoredFailure(new RuntimeException("wrapped", full))).isTrue();
        assertThat(RoutingConfiguration.isIgnoredFailure(
                new RuntimeException(new BlockedDestinationException(Reason.BLOCKED_ADDRESS)))).isTrue();
        assertThat(RoutingConfiguration.isIgnoredFailure(new java.net.ConnectException("refused"))).isFalse();
        assertThat(RoutingConfiguration.isIgnoredFailure(new java.util.concurrent.TimeoutException("slow")))
                .isFalse();
        assertThat(RoutingConfiguration.isIgnoredFailure(new IllegalStateException("BulkheadFullException")))
                .isFalse();
    }
}
