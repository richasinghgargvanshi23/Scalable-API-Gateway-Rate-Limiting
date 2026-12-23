package com.richasingh.apigateway.gateway.events;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * How the gateway follows configuration changes announced by admin-service ({@code gateway.config-events.*},
 * architecture section 7.3).
 *
 * @param subscribe           receive change events on the Redis channel (layer 1: applied within milliseconds)
 * @param versionPollInterval how often the Redis version counter is read to detect missed events (layer 2)
 * @param missedEventGrace    how long a version increase may wait for its event before the gateway assumes the event
 *                            was lost and clears all caches. The worst case for a missed event is therefore
 *                            {@code versionPollInterval + missedEventGrace}.
 * @param redisTimeout        how long one version read may take
 */
@ConfigurationProperties("gateway.config-events")
public record ConfigEventsProperties(
        @DefaultValue("true") boolean subscribe,
        @DefaultValue("5s") Duration versionPollInterval,
        @DefaultValue("1s") Duration missedEventGrace,
        @DefaultValue("2s") Duration redisTimeout) {

    public ConfigEventsProperties {
        if (versionPollInterval == null || versionPollInterval.compareTo(Duration.ofMillis(100)) < 0) {
            throw new IllegalArgumentException("gateway.config-events.version-poll-interval must be at least 100ms");
        }
        if (missedEventGrace == null || missedEventGrace.isNegative()) {
            throw new IllegalArgumentException("gateway.config-events.missed-event-grace must not be negative");
        }
        if (redisTimeout == null || redisTimeout.isNegative() || redisTimeout.isZero()) {
            throw new IllegalArgumentException("gateway.config-events.redis-timeout must be a positive duration");
        }
    }
}
