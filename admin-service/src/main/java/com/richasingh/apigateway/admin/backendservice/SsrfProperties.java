package com.richasingh.apigateway.admin.backendservice;

import com.richasingh.apigateway.common.ssrf.CidrBlock;
import com.richasingh.apigateway.common.ssrf.SsrfSettings;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * SSRF policy settings for backend target URLs, bound from {@code apigw.ssrf.*} (architecture section 8.1). Invalid
 * values stop the service at startup.
 *
 * @param allowHttp    allow plain {@code http} targets (default {@code false}: {@code https} only)
 * @param allowedPorts ports a target may use
 * @param allowedCidrs private ranges to allow, for example the Compose backend subnet; the absolute blocklist
 *                     (loopback, link-local, metadata, ...) can never be allowed
 * @param allowLoopback development only: allow loopback targets such as {@code http://localhost:8090}. Default
 *                     {@code false}; link-local, metadata and the rest of the blocklist stay blocked regardless
 */
@ConfigurationProperties("apigw.ssrf")
public record SsrfProperties(
        @DefaultValue("false") boolean allowHttp,
        @DefaultValue({"80", "443", "8080", "8443"}) Set<Integer> allowedPorts,
        @DefaultValue List<String> allowedCidrs,
        @DefaultValue("false") boolean allowLoopback) {

    public SsrfProperties {
        allowedCidrs = allowedCidrs.stream().map(String::trim).filter(cidr -> !cidr.isEmpty()).toList();
        // Parse now so that a typo fails startup instead of the first write.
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
