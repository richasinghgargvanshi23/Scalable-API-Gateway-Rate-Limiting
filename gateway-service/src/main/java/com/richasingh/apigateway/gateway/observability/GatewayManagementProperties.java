package com.richasingh.apigateway.gateway.observability;

import com.richasingh.apigateway.common.management.ManagementToken;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Access to the management server ({@code gateway.management.*}), checked at startup.
 *
 * @param token the scrape token ({@code GATEWAY_MANAGEMENT_TOKEN}): Base64 of at least 32 random bytes. Required;
 *              there is no default. Prometheus sends it as {@code Authorization: Bearer <token>}; it unlocks the
 *              metrics and detailed health. Never logged.
 */
@ConfigurationProperties("gateway.management")
public record GatewayManagementProperties(String token) {

    static final String SETTING = "gateway.management.token (GATEWAY_MANAGEMENT_TOKEN)";

    public GatewayManagementProperties {
        ManagementToken.of(token, SETTING);
    }

    /** The validated token; only its digest is kept. */
    public ManagementToken managementToken() {
        return ManagementToken.of(token, SETTING);
    }

    /** Never print the token. */
    @Override
    public String toString() {
        return "GatewayManagementProperties[token=****]";
    }
}
