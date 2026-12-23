package com.richasingh.apigateway.admin.observability;

import com.richasingh.apigateway.admin.event.ConfigChangePublisher;
import com.richasingh.apigateway.common.management.ManagementToken;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.core.instrument.config.MeterFilter;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Observability of admin-service (Phase 10, architecture section 4.7).
 *
 * <ul>
 *   <li>The management token ({@link AdminManagementProperties}), validated at startup.</li>
 *   <li>{@value #CONFIG_EVENTS}: configuration changes announced to the gateways through Redis, labelled
 *       {@code result=published|failed} (a failed announcement is converged by the gateways' cache TTL).</li>
 *   <li>Label safety: network addresses and ports are removed from every meter (the Redis client labels its command
 *       meters with the Redis address).</li>
 * </ul>
 *
 * <p>Login attempts are counted by {@link LoginMetrics}; per-endpoint latency, including each analytics report, is
 * Spring Boot's {@code http.server.requests} with templated URIs.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AdminManagementProperties.class)
public class AdminObservabilityConfiguration {

    public static final String CONFIG_EVENTS = "admin.config_events";

    /** Tag keys that hold network addresses or ports (Lettuce metrics and observation conventions). */
    static final Set<String> ADDRESS_TAGS = Set.of("local", "remote", "net.sock.peer.addr", "net.sock.peer.port",
            "net.peer.name", "net.peer.port", "network.peer.address", "network.peer.port", "server.address",
            "server.port", "client.address", "client.port");

    @Bean
    ManagementToken adminManagementToken(AdminManagementProperties properties) {
        return properties.managementToken();
    }

    @Bean
    MeterFilter addressLabelRemoval() {
        return new MeterFilter() {
            @Override
            public Meter.Id map(Meter.Id id) {
                if (id.getTags().stream().noneMatch(tag -> ADDRESS_TAGS.contains(tag.getKey()))) {
                    return id;
                }
                List<Tag> kept = id.getTags().stream().filter(tag -> !ADDRESS_TAGS.contains(tag.getKey())).toList();
                return id.replaceTags(kept);
            }
        };
    }

    @Bean
    MeterBinder configEventMeters(ConfigChangePublisher publisher) {
        return registry -> {
            FunctionCounter.builder(CONFIG_EVENTS, publisher, ConfigChangePublisher::published)
                    .description("Configuration changes announced to the gateways").tag("result", "published")
                    .register(registry);
            FunctionCounter.builder(CONFIG_EVENTS, publisher, ConfigChangePublisher::failed)
                    .description("Configuration changes announced to the gateways").tag("result", "failed")
                    .register(registry);
        };
    }
}
