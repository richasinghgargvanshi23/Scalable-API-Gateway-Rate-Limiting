package com.richasingh.apigateway.gateway.routing;

import com.richasingh.apigateway.gateway.ssrf.BlockedDestinationException;
import com.richasingh.apigateway.gateway.web.ErrorClassifier;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.timelimiter.TimeLimiterConfig;
import java.time.Duration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4JCircuitBreakerFactory;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JConfigBuilder;
import org.springframework.cloud.client.circuitbreaker.Customizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Routing and resilience settings (architecture sections 3.1 and 3.3). */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({GatewayRoutingProperties.class, GatewayResilienceProperties.class})
public class RoutingConfiguration {

    /**
     * Upper bound for the Resilience4j time limiter. Timeouts are enforced by the HTTP client per route (response
     * timeouts up to 120 s); the time limiter is also switched off in {@code application.yml}, and this value only
     * guarantees it can never cut a response short if that setting is removed.
     */
    static final Duration TIME_LIMITER_CEILING = Duration.ofSeconds(130);

    @Bean
    Customizer<ReactiveResilience4JCircuitBreakerFactory> routeCircuitBreakerDefaults(
            GatewayResilienceProperties properties) {
        GatewayResilienceProperties.CircuitBreaker settings = properties.circuitBreaker();
        CircuitBreakerConfig circuitBreaker = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(settings.slidingWindowSize())
                .minimumNumberOfCalls(settings.minimumNumberOfCalls())
                .failureRateThreshold(settings.failureRateThreshold())
                .waitDurationInOpenState(settings.waitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(settings.permittedCallsInHalfOpenState())
                // Neither counts as a failure nor as a success: an SSRF refusal is a configuration problem, and a
                // full bulkhead (the route's concurrent-call limit) is gateway-side load shedding: the backend was
                // never called. Resilience4j applies the bulkhead inside the circuit breaker, so without this a burst
                // of concurrent requests would raise the failure rate and could open the circuit.
                .ignoreException(RoutingConfiguration::isIgnoredFailure)
                .build();
        TimeLimiterConfig timeLimiter = TimeLimiterConfig.custom().timeoutDuration(TIME_LIMITER_CEILING).build();
        return factory -> factory.configureDefault(id -> new Resilience4JConfigBuilder(id)
                .circuitBreakerConfig(circuitBreaker)
                .timeLimiterConfig(timeLimiter)
                .build());
    }

    /** Failures the route circuit breaker ignores (counted neither as failures nor as successes). */
    static boolean isIgnoredFailure(Throwable failure) {
        return isSsrfRefusal(failure) || ErrorClassifier.isBulkheadRejection(failure);
    }

    static boolean isSsrfRefusal(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 32; depth++, current = current.getCause()) {
            if (current instanceof BlockedDestinationException) {
                return true;
            }
        }
        return false;
    }
}
