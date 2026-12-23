package com.richasingh.apigateway.gateway.routing;

import java.time.Duration;
import java.util.Objects;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Resilience settings applied to every route ({@code gateway.resilience.*}, architecture section 3.3). Timeouts are
 * per backend service and come from the {@code backend_services} table.
 *
 * @param circuitBreaker per-route circuit breaker
 * @param retry          retry of idempotent requests for services with {@code retry_enabled}
 */
@ConfigurationProperties("gateway.resilience")
public record GatewayResilienceProperties(
        @DefaultValue CircuitBreaker circuitBreaker,
        @DefaultValue Retry retry) {

    /**
     * One circuit breaker per route, counting connection failures and timeouts (not backend 4xx/5xx responses,
     * which are passed through). While it is open, the route answers 503 immediately without calling the backend.
     *
     * @param enabled                 whether routes get a circuit breaker
     * @param failureRateThreshold    failure percentage (1-100) that opens the circuit
     * @param slidingWindowSize       number of most recent calls the failure rate is computed over
     * @param minimumNumberOfCalls    calls needed before the failure rate is evaluated
     * @param waitDurationInOpenState how long the circuit stays open before trial calls are allowed
     * @param permittedCallsInHalfOpenState trial calls allowed while half-open
     */
    public record CircuitBreaker(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("50") float failureRateThreshold,
            @DefaultValue("20") int slidingWindowSize,
            @DefaultValue("10") int minimumNumberOfCalls,
            @DefaultValue("30s") Duration waitDurationInOpenState,
            @DefaultValue("3") int permittedCallsInHalfOpenState) {

        public CircuitBreaker {
            Objects.requireNonNull(waitDurationInOpenState, "waitDurationInOpenState");
            if (failureRateThreshold <= 0 || failureRateThreshold > 100) {
                throw new IllegalArgumentException("failure-rate-threshold must be in (0, 100]");
            }
            if (slidingWindowSize < 1 || minimumNumberOfCalls < 1 || permittedCallsInHalfOpenState < 1) {
                throw new IllegalArgumentException("circuit-breaker window and call counts must be positive");
            }
        }
    }

    /**
     * Retries only {@code GET} and {@code HEAD} (idempotent), only after a connection failure or a backend
     * {@code 502}/{@code 503}; never after a response timeout, which would multiply the load on a slow backend.
     *
     * @param retries      extra attempts after the first (0-3); 0 disables retries
     * @param firstBackoff wait before the first retry
     * @param maxBackoff   upper bound of the exponential backoff
     */
    public record Retry(
            @DefaultValue("1") int retries,
            @DefaultValue("50ms") Duration firstBackoff,
            @DefaultValue("500ms") Duration maxBackoff) {

        public Retry {
            Objects.requireNonNull(firstBackoff, "firstBackoff");
            Objects.requireNonNull(maxBackoff, "maxBackoff");
            if (retries < 0 || retries > 3) {
                throw new IllegalArgumentException("gateway.resilience.retry.retries must be between 0 and 3");
            }
            if (firstBackoff.isNegative() || firstBackoff.isZero() || maxBackoff.compareTo(firstBackoff) < 0) {
                throw new IllegalArgumentException("retry backoff must be positive and max-backoff >= first-backoff");
            }
        }
    }
}
