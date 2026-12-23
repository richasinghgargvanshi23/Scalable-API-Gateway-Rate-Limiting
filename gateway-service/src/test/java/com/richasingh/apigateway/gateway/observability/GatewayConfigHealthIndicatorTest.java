package com.richasingh.apigateway.gateway.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.gateway.events.ConfigChangeListener;
import com.richasingh.apigateway.gateway.events.ConfigChangeListener.StartupBaseline;
import com.richasingh.apigateway.gateway.ratelimit.RateLimitPolicies;
import com.richasingh.apigateway.gateway.ratelimit.RateLimitPolicyStore;
import com.richasingh.apigateway.gateway.ratelimit.RateLimitProperties;
import com.richasingh.apigateway.gateway.routing.BackendRouteLocator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

class GatewayConfigHealthIndicatorTest {

    private final BackendRouteLocator routes = mock(BackendRouteLocator.class);
    private final RateLimitPolicyStore policies = mock(RateLimitPolicyStore.class);
    private final ConfigChangeListener configEvents = mock(ConfigChangeListener.class);

    @BeforeEach
    void baselineReadAtStartup() {
        when(configEvents.startupBaseline()).thenReturn(StartupBaseline.ESTABLISHED);
    }

    @Test
    void outOfServiceUntilTheStartupVersionBaselineStepHasFinishedEvenWithEverythingLoaded() {
        when(configEvents.startupBaseline()).thenReturn(StartupBaseline.PENDING);
        when(routes.hasLoadedRoutes()).thenReturn(true);
        when(policies.current()).thenReturn(Optional.of(loadedPolicies()));

        Health health = health(true);

        assertThat(health.getStatus()).isEqualTo(Status.OUT_OF_SERVICE);
        assertThat(health.getDetails()).containsEntry("configVersionBaseline", "pending");
    }

    @Test
    void readyWhenRedisCouldNotBeReadAtStartupBecauseRedisDoesNotDecideReadiness() {
        when(configEvents.startupBaseline()).thenReturn(StartupBaseline.UNAVAILABLE);
        when(routes.hasLoadedRoutes()).thenReturn(true);
        when(policies.current()).thenReturn(Optional.of(loadedPolicies()));

        Health health = health(true);

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("configVersionBaseline",
                "Redis unreadable at startup; reload on first read");
    }

    @Test
    void outOfServiceUntilRoutesHaveBeenLoaded() {
        when(routes.hasLoadedRoutes()).thenReturn(false);
        when(policies.current()).thenReturn(Optional.of(loadedPolicies()));

        Health health = health(true);

        assertThat(health.getStatus()).isEqualTo(Status.OUT_OF_SERVICE);
        assertThat(health.getDetails()).containsEntry("routesLoaded", false)
                .containsEntry("rateLimitPoliciesLoaded", true);
    }

    @Test
    void outOfServiceUntilPoliciesHaveBeenLoadedWhenRateLimitingIsEnabled() {
        when(routes.hasLoadedRoutes()).thenReturn(true);
        when(policies.current()).thenReturn(Optional.empty());

        Health health = health(true);

        assertThat(health.getStatus()).isEqualTo(Status.OUT_OF_SERVICE);
        assertThat(health.getDetails()).containsEntry("routesLoaded", true)
                .containsEntry("rateLimitPoliciesLoaded", false);
    }

    @Test
    void upOnceRoutesAndPoliciesHaveBeenLoaded() {
        when(routes.hasLoadedRoutes()).thenReturn(true);
        when(policies.current()).thenReturn(Optional.of(loadedPolicies()));

        Health health = health(true);

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("configVersionBaseline", "read before the initial loads");
    }

    @Test
    void policiesAreIgnoredWhenRateLimitingIsDisabled() {
        when(routes.hasLoadedRoutes()).thenReturn(true);

        Health health = health(false);

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("rateLimitPoliciesLoaded", "rate limiting disabled");
        verify(routes).hasLoadedRoutes();
        verifyNoMoreInteractions(policies);
    }

    private Health health(boolean rateLimitingEnabled) {
        return new GatewayConfigHealthIndicator(routes, policies, properties(rateLimitingEnabled), configEvents)
                .health().block();
    }

    private static RateLimitPolicies loadedPolicies() {
        return RateLimitPolicies.of(List.of(), properties(true).defaultPolicy());
    }

    private static RateLimitProperties properties(boolean enabled) {
        return new Binder(new MapConfigurationPropertySource(Map.of("gateway.rate-limit.enabled",
                String.valueOf(enabled)))).bindOrCreate("gateway.rate-limit", RateLimitProperties.class);
    }
}
