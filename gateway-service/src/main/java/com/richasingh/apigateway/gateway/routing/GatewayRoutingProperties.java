package com.richasingh.apigateway.gateway.routing;

import java.time.Duration;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How the gateway keeps its route table in step with the {@code backend_services} table ({@code gateway.routing.*}).
 *
 * @param refreshInterval   how often routes are reloaded from the database. This is the upper bound on how long a
 *                          change made through the admin API can take to apply when the Redis notification is
 *                          missed and the configuration-version poll cannot reach Redis. At least one second.
 *                          Immediate reloads on {@code ROUTES_CHANGED} events are handled by
 *                          {@code ConfigChangeListener} ({@code gateway.config-events.*}).
 */
@ConfigurationProperties("gateway.routing")
public record GatewayRoutingProperties(
        @DefaultValue("30s") Duration refreshInterval) {

    public GatewayRoutingProperties {
        Objects.requireNonNull(refreshInterval, "refreshInterval");
        if (refreshInterval.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException("gateway.routing.refresh-interval must be at least 1s");
        }
    }
}
