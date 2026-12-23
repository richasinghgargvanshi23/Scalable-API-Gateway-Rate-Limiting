package com.richasingh.apigateway.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.richasingh.apigateway.common.ssrf.UnsafeUrlException.Reason;
import com.richasingh.apigateway.gateway.ssrf.BlockedDestinationException;
import com.richasingh.apigateway.gateway.web.ErrorClassifier;
import com.richasingh.apigateway.gateway.web.GatewayError;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.timelimiter.TimeLimiterRegistry;
import java.net.ConnectException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4JCircuitBreakerFactory;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4jBulkheadProvider;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JConfigurationProperties;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreaker;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * The route circuit breaker exactly as the gateway builds it ({@link RoutingConfiguration}'s customizer on Spring
 * Cloud CircuitBreaker's real Resilience4j factory and bulkhead provider), without HTTP. Spring Cloud applies the
 * bulkhead inside the circuit breaker, so these tests show that a full bulkhead is not seen as a backend failure,
 * while genuine failures still open the circuit. Bulkhead limit 2; circuit window 4 calls, 50 %.
 */
class RouteBulkheadIsolationTest {

    private static final String ROUTE = "orders";

    private BulkheadRegistry bulkheads;
    private ReactiveResilience4JCircuitBreakerFactory factory;
    private ReactiveCircuitBreaker route;

    @BeforeEach
    void routeCircuitBreakerAsConfiguredByTheGateway() {
        GatewayResilienceProperties properties = new Binder(new MapConfigurationPropertySource(Map.of(
                "gateway.resilience.circuit-breaker.sliding-window-size", "4",
                "gateway.resilience.circuit-breaker.minimum-number-of-calls", "4")))
                .bindOrCreate("gateway.resilience", GatewayResilienceProperties.class);
        bulkheads = BulkheadRegistry.of(BulkheadConfig.custom().maxConcurrentCalls(2).maxWaitDuration(Duration.ZERO)
                .build());
        factory = new ReactiveResilience4JCircuitBreakerFactory(CircuitBreakerRegistry.ofDefaults(),
                TimeLimiterRegistry.ofDefaults(), new ReactiveResilience4jBulkheadProvider(bulkheads),
                new Resilience4JConfigurationProperties());
        new RoutingConfiguration().routeCircuitBreakerDefaults(properties).customize(factory);
        route = factory.create(ROUTE);
    }

    @Test
    void callsOverTheLimitAreRejectedWithoutTouchingTheCircuitBreakerStatistics() {
        Sinks.Empty<Void> release = Sinks.empty();
        List<String> results = new ArrayList<>();
        List<Disposable> holders = List.of(hold(release, results), hold(release, results));
        assertThat(bulkhead().getMetrics().getAvailableConcurrentCalls()).isZero();

        for (int i = 0; i < 10; i++) {
            Throwable rejected = catchThrowable(() -> call(Mono.just("never called")));
            assertThat(ErrorClassifier.isBulkheadRejection(rejected)).as("rejection %d", i).isTrue();
            assertThat(new ErrorClassifier().classify(rejected)).isEqualTo(GatewayError.UPSTREAM_CONCURRENCY_LIMIT);
        }
        CircuitBreaker.Metrics metrics = breaker().getMetrics();
        assertThat(metrics.getNumberOfFailedCalls()).isZero();
        assertThat(metrics.getNumberOfSuccessfulCalls()).isZero();
        assertThat(metrics.getNumberOfBufferedCalls()).isZero();
        assertThat(metrics.getNumberOfNotPermittedCalls()).isZero();
        assertThat(breaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);

        release.tryEmitEmpty();
        assertThat(results).containsExactly("held", "held");
        assertThat(holders).allMatch(Disposable::isDisposed);
        assertThat(breaker().getMetrics().getNumberOfSuccessfulCalls()).isEqualTo(2);
        assertThat(bulkhead().getMetrics().getAvailableConcurrentCalls()).isEqualTo(2);
        // Below the limit, calls pass again.
        assertThat(call(Mono.just("ok"))).isEqualTo("ok");
    }

    @Test
    void rejectionsDoNotDiluteOrRaiseTheFailureRateOfRealCalls() {
        call(Mono.just("ok"));
        call(Mono.just("ok"));
        call(Mono.just("ok"));
        catchThrowable(() -> call(Mono.error(new ConnectException("refused"))));

        Sinks.Empty<Void> release = Sinks.empty();
        hold(release, new ArrayList<>());
        hold(release, new ArrayList<>());
        for (int i = 0; i < 10; i++) {
            catchThrowable(() -> call(Mono.just("never called")));
        }
        release.tryEmitEmpty();

        // Without the ignore rule the 10 rejections would be 10 failures and the circuit would be open.
        // The window (last 4 recorded calls) holds only real calls: S, F, S, S (the 2 released holders).
        CircuitBreaker.Metrics metrics = breaker().getMetrics();
        assertThat(metrics.getNumberOfBufferedCalls()).isEqualTo(4);
        assertThat(metrics.getNumberOfFailedCalls()).isEqualTo(1);
        assertThat(metrics.getNumberOfSuccessfulCalls()).isEqualTo(3);
        assertThat(breaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void cancelledCallsReleaseTheirBulkheadPermits() {
        Sinks.Empty<Void> neverReleased = Sinks.empty();
        Disposable first = hold(neverReleased, new ArrayList<>());
        Disposable second = hold(neverReleased, new ArrayList<>());
        assertThat(bulkhead().getMetrics().getAvailableConcurrentCalls()).isZero();

        first.dispose();
        second.dispose();

        assertThat(bulkhead().getMetrics().getAvailableConcurrentCalls()).isEqualTo(2);
        assertThat(call(Mono.just("ok"))).isEqualTo("ok");
        assertThat(breaker().getMetrics().getNumberOfFailedCalls()).isZero();
    }

    @Test
    void genuineFailuresStillOpenTheCircuit() {
        for (int i = 0; i < 4; i++) {
            Throwable failure = catchThrowable(() -> call(Mono.error(new ConnectException("refused"))));
            // block() wraps checked exceptions; the circuit breaker saw the ConnectException itself.
            assertThat(reactor.core.Exceptions.unwrap(failure)).isInstanceOf(ConnectException.class);
        }
        assertThat(breaker().getMetrics().getNumberOfFailedCalls()).isEqualTo(4);
        assertThat(breaker().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(catchThrowable(() -> call(Mono.just("ok")))).isInstanceOf(CallNotPermittedException.class);
    }

    @Test
    void ssrfRefusalsStayIgnoredAsBefore() {
        for (int i = 0; i < 6; i++) {
            catchThrowable(() -> call(Mono.error(new BlockedDestinationException(Reason.BLOCKED_ADDRESS))));
        }
        assertThat(breaker().getMetrics().getNumberOfFailedCalls()).isZero();
        assertThat(breaker().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    /** Starts a call that keeps its bulkhead permit until {@code release} completes. */
    private Disposable hold(Sinks.Empty<Void> release, List<String> results) {
        return route.run(release.asMono().thenReturn("held"), Mono::error).subscribe(results::add, error -> { });
    }

    private String call(Mono<String> backend) {
        return route.run(backend, Mono::error).block(Duration.ofSeconds(5));
    }

    private CircuitBreaker breaker() {
        return factory.getCircuitBreakerRegistry().circuitBreaker(ROUTE);
    }

    private Bulkhead bulkhead() {
        return bulkheads.bulkhead(ROUTE);
    }
}
