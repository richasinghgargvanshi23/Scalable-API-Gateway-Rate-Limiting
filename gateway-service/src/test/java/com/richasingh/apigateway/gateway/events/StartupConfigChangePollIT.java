package com.richasingh.apigateway.gateway.events;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.common.event.ConfigChangeType;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

/**
 * The startup race on the version-poll fallback, as on the second instance of {@code GatewayMultiInstanceIT}:
 * events are disabled and the change committed between the initial loads and readiness moves only the version
 * counter. Because the baseline was read before the initial loads, the poll sees a version above it and reloads
 * routes and policies. Requires Docker for PostgreSQL and Redis.
 */
@Import(StartupConfigChangePollIT.Recording.class)
@TestPropertySource(properties = {
        "gateway.config-events.subscribe=false",
        "gateway.rate-limit.policy-refresh-interval=1h"})
class StartupConfigChangePollIT extends StartupConfigChangeScenario {

    static final Recorder RECORDER = new Recorder(false);

    @TestConfiguration(proxyBeanMethods = false)
    static class Recording {
        @Bean
        static BeanPostProcessor startupRaceRepositories(BeanFactory beans) {
            return recordingRepositories(RECORDER, beans);
        }
    }

    @Override
    Recorder recorder() {
        return RECORDER;
    }

    @Override
    void assertAppliedThroughTheExpectedPath() {
        assertThat(listener.subscriptionActive()).isFalse();
        assertThat(listener.resyncs()).isGreaterThanOrEqualTo(1);
        for (ConfigChangeType type : ConfigChangeType.values()) {
            assertThat(listener.appliedEvents(type)).as(type.name()).isZero();
        }
    }
}
