package com.richasingh.apigateway.admin.backendservice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** Binds {@code apigw.ssrf.*} the way Spring Boot does at startup, including the comma-separated env var form. */
class SsrfPropertiesTest {

    @Test
    void defaultsAreHttpsOnlyOnStandardPortsWithNoPrivateRanges() {
        SsrfProperties properties = bind(Map.of());

        assertThat(properties.allowHttp()).isFalse();
        assertThat(properties.allowedPorts()).containsExactlyInAnyOrder(80, 443, 8080, 8443);
        assertThat(properties.allowedCidrs()).isEmpty();
        assertThat(properties.allowLoopback()).isFalse();
        assertThat(properties.toSettings().allowLoopback()).isFalse();
    }

    @Test
    void loopbackCanBeOptedIntoForDevelopment() {
        SsrfProperties properties = bind(Map.of("apigw.ssrf.allow-loopback", "true"));

        assertThat(properties.toSettings().allowLoopback()).isTrue();
    }

    @Test
    void anEmptyCidrListFromAnUnsetEnvironmentVariableMeansNoRanges() {
        assertThat(bind(Map.of("apigw.ssrf.allowed-cidrs", "")).allowedCidrs()).isEmpty();
    }

    @Test
    void commaSeparatedValuesAreBoundAndTrimmed() {
        SsrfProperties properties = bind(Map.of(
                "apigw.ssrf.allow-http", "true",
                "apigw.ssrf.allowed-ports", "443,9443",
                "apigw.ssrf.allowed-cidrs", "10.20.0.0/16, 172.18.0.0/16"));

        assertThat(properties.allowHttp()).isTrue();
        assertThat(properties.allowedPorts()).containsExactlyInAnyOrder(443, 9443);
        assertThat(properties.allowedCidrs()).containsExactly("10.20.0.0/16", "172.18.0.0/16");
        assertThat(properties.toSettings().allowedCidrs()).hasSize(2);
    }

    @Test
    void aMalformedCidrStopsStartup() {
        assertThatThrownBy(() -> bind(Map.of("apigw.ssrf.allowed-cidrs", "10.20.0.1/16")))
                .isInstanceOf(BindException.class)
                .hasStackTraceContaining("Invalid apigw.ssrf settings");
    }

    @Test
    void anInvalidPortStopsStartup() {
        assertThatThrownBy(() -> bind(Map.of("apigw.ssrf.allowed-ports", "0")))
                .isInstanceOf(BindException.class);
    }

    private static SsrfProperties bind(Map<String, String> values) {
        return new Binder(new MapConfigurationPropertySource(values))
                .bindOrCreate("apigw.ssrf", SsrfProperties.class);
    }
}
