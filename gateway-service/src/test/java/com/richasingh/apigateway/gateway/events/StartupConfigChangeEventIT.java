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
 * The startup race with Redis events enabled (the default): the change committed between the initial loads and
 * readiness is announced with its {@code ROUTES_CHANGED} and {@code RATE_LIMITS_CHANGED} events, and the instance
 * applies both events. Requires Docker for PostgreSQL and Redis.
 */
@Import(StartupConfigChangeEventIT.Recording.class)
@TestPropertySource(properties = {
        "gateway.config-events.subscribe=true",
        "gateway.rate-limit.policy-refresh-interval=1h"})
class StartupConfigChangeEventIT extends StartupConfigChangeScenario {

    static final Recorder RECORDER = new Recorder(true);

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
        assertThat(listener.subscriptionActive()).isTrue();
        assertThat(listener.appliedEvents(ConfigChangeType.ROUTES_CHANGED)).isGreaterThanOrEqualTo(1);
        assertThat(listener.appliedEvents(ConfigChangeType.RATE_LIMITS_CHANGED)).isGreaterThanOrEqualTo(1);
    }
}
