package com.richasingh.apigateway.gateway.ssrf;

import com.richasingh.apigateway.common.ssrf.CidrBlock;
import com.richasingh.apigateway.common.ssrf.SsrfSettings;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * SSRF policy settings, bound from {@code apigw.ssrf.*}: the same keys and environment variables as admin-service,
 * so that both services apply the same policy. Invalid values stop the gateway at startup.
 *
 * @param allowHttp     allow plain {@code http} backends (default {@code false})
 * @param allowedPorts  ports a backend may use
 * @param allowedCidrs  private ranges backends may use, for example the Compose backend subnet
 * @param allowLoopback development and tests only: allow loopback backends (default {@code false})
 */
@ConfigurationProperties("apigw.ssrf")
public record GatewaySsrfProperties(
        @DefaultValue("false") boolean allowHttp,
        @DefaultValue({"80", "443", "8080", "8443"}) Set<Integer> allowedPorts,
        @DefaultValue List<String> allowedCidrs,
        @DefaultValue("false") boolean allowLoopback) {

    public GatewaySsrfProperties {
        allowedCidrs = allowedCidrs.stream().map(String::trim).filter(cidr -> !cidr.isEmpty()).toList();
        toSettings(allowHttp, allowedPorts, allowedCidrs, allowLoopback);
    }

    public SsrfSettings toSettings() {
        return toSettings(allowHttp, allowedPorts, allowedCidrs, allowLoopback);
    }

    private static SsrfSettings toSettings(boolean allowHttp, Set<Integer> ports, List<String> cidrs,
                                           boolean allowLoopback) {
        try {
            return new SsrfSettings(allowHttp, ports, cidrs.stream().map(CidrBlock::parse).toList(), allowLoopback);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid apigw.ssrf settings: " + ex.getMessage(), ex);
        }
    }
}
