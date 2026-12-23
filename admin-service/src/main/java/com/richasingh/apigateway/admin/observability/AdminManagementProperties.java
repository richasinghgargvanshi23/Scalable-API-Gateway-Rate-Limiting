package com.richasingh.apigateway.admin.observability;

import com.richasingh.apigateway.common.management.ManagementToken;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Access to the management server ({@code admin.management.*}), checked at startup.
 *
 * @param token the scrape token ({@code ADMIN_MANAGEMENT_TOKEN}): Base64 of at least 32 random bytes. Required;
 *              there is no default. Prometheus sends it as {@code Authorization: Bearer <token>}; it unlocks the
 *              metrics and the detailed health. Never logged.
 */
@ConfigurationProperties("admin.management")
public record AdminManagementProperties(String token) {

    static final String SETTING = "admin.management.token (ADMIN_MANAGEMENT_TOKEN)";

    public AdminManagementProperties {
        ManagementToken.of(token, SETTING);
    }

    /** The validated token; only its digest is kept. */
    public ManagementToken managementToken() {
        return ManagementToken.of(token, SETTING);
    }

    /** Never print the token. */
    @Override
    public String toString() {
        return "AdminManagementProperties[token=****]";
    }
}
