package com.richasingh.apigateway.gateway.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.richasingh.apigateway.common.ssrf.UnsafeUrlException.Reason;
import com.richasingh.apigateway.gateway.ssrf.BlockedDestinationException;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.timeout.ReadTimeoutException;
import io.netty.channel.unix.Errors;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.channels.ClosedChannelException;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.support.NotFoundException;
import org.springframework.cloud.gateway.support.ServiceUnavailableException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.mockito.Mockito;
import reactor.netty.http.client.PrematureCloseException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException;

class ErrorClassifierTest {

    private final ErrorClassifier classifier = new ErrorClassifier();

    @Test
    void aDeliberateRejectionKeepsItsOwnErrorWhereverItIsWrapped() {
        GatewayRejectionException rejection = new GatewayRejectionException(GatewayError.AUTH_UNAVAILABLE, null,
                new ConnectException("database refused"));
        assertThat(classifier.classify(rejection)).isEqualTo(GatewayError.AUTH_UNAVAILABLE);
        assertThat(classifier.classify(new RuntimeException("wrapped",
                new GatewayRejectionException(GatewayError.FORBIDDEN_SERVICE)))).isEqualTo(GatewayError.FORBIDDEN_SERVICE);
    }

    @Test
    void unknownRouteIs404RouteNotFound() {
        assertThat(classifier.classify(new ResponseStatusException(HttpStatus.NOT_FOUND)))
                .isEqualTo(GatewayError.ROUTE_NOT_FOUND);
    }

    @Test
    void connectionFailuresAre503() {
        assertThat(classifier.classify(new ConnectException("Connection refused: /127.0.0.1:1")))
                .isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
        assertThat(classifier.classify(new RuntimeException("wrapped", new ConnectTimeoutException("timeout"))))
                .isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
        assertThat(classifier.classify(new UnknownHostException("orders.internal")))
                .isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
        assertThat(classifier.classify(new PoolAcquireTimeoutException(java.time.Duration.ofSeconds(2))))
                .isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
        assertThat(classifier.classify(new ServiceUnavailableException()))
                .isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
    }

    /**
     * A backend that stops while the gateway holds a pooled keep-alive connection to it is seen either as a refused
     * new connection or as a lost existing one, depending on timing. Both must be the same 503.
     */
    @Test
    void aConnectionLostBeforeTheResponseIs503LikeARefusedOne() {
        assertThat(classifier.classify(new SocketException("Connection reset")))
                .isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
        assertThat(classifier.classify(new SocketException("Connection reset by peer")))
                .isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
        assertThat(classifier.classify(new SocketException("Broken pipe")))
                .isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
        assertThat(classifier.classify(PrematureCloseException.TEST_EXCEPTION))
                .isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
        assertThat(classifier.classify(new ClosedChannelException()))
                .isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
        // As Reactor Netty and Spring Cloud Gateway deliver them: wrapped, or suppressed by another failure.
        assertThat(classifier.classify(new IllegalStateException("wrapped", new SocketException("Connection reset"))))
                .isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
        RuntimeException withSuppressed = new RuntimeException("outer");
        withSuppressed.addSuppressed(PrematureCloseException.TEST_EXCEPTION);
        assertThat(classifier.classify(withSuppressed)).isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
        assertThat(classifier.classify(new SocketException("Connection reset")))
                .isEqualTo(classifier.classify(new ConnectException("Connection refused")));
    }

    @Test
    void theNativeLinuxTransportsConnectionResetIs503() {
        // Linux's epoll transport reports a reset as NativeIoException. Its constructor needs the native library,
        // which is not available on every build machine, so a mock (no constructor call) of the real type is used.
        Errors.NativeIoException reset = Mockito.mock(Errors.NativeIoException.class);
        Mockito.when(reset.getSuppressed()).thenReturn(new Throwable[0]);

        assertThat(classifier.classify(new RuntimeException("wrapped", reset)))
                .isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
    }

    @Test
    void otherIoFailuresStayUnexpectedGatewayErrors() {
        assertThat(classifier.classify(new IOException("disk full"))).isEqualTo(GatewayError.GATEWAY_ERROR);
        assertThat(classifier.classify(new IllegalStateException("bug"))).isEqualTo(GatewayError.GATEWAY_ERROR);
    }

    @Test
    void timeoutsStill504AndSsrfStill502WhenAConnectionErrorIsAlsoInTheChain() {
        assertThat(classifier.classify(new SocketException("Connection reset", ReadTimeoutException.INSTANCE)))
                .isEqualTo(GatewayError.UPSTREAM_TIMEOUT);
        assertThat(classifier.classify(new SocketException("Connection reset",
                new BlockedDestinationException(Reason.BLOCKED_ADDRESS)))).isEqualTo(GatewayError.SSRF_BLOCKED);
    }

    @Test
    void anOpenCircuitIs503() {
        CircuitBreaker breaker = CircuitBreaker.ofDefaults("orders");
        breaker.transitionToOpenState();

        assertThat(classifier.classify(CallNotPermittedException.createCallNotPermittedException(breaker)))
                .isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
    }

    @Test
    void aFullBulkheadIs503UpstreamConcurrencyLimitStoredAsConcurrencyLimited() {
        io.github.resilience4j.bulkhead.BulkheadFullException full = bulkheadFull();

        GatewayError error = classifier.classify(full);
        assertThat(error).isEqualTo(GatewayError.UPSTREAM_CONCURRENCY_LIMIT);
        assertThat(error.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(error.code()).isEqualTo("UPSTREAM_CONCURRENCY_LIMIT");
        assertThat(error.outcome()).isEqualTo(GatewayOutcome.CONCURRENCY_LIMITED);
        // Generic text: no route name, limit or library detail.
        assertThat(error.detail()).doesNotContain("orders").doesNotContainIgnoringCase("bulkhead");
    }

    @Test
    void aFullBulkheadIsRecognisedWrappedAndSuppressed() {
        io.github.resilience4j.bulkhead.BulkheadFullException full = bulkheadFull();
        assertThat(classifier.classify(new RuntimeException("outer", new IllegalStateException("inner", full))))
                .isEqualTo(GatewayError.UPSTREAM_CONCURRENCY_LIMIT);
        RuntimeException withSuppressed = new RuntimeException("composite");
        withSuppressed.addSuppressed(full);
        assertThat(classifier.classify(withSuppressed)).isEqualTo(GatewayError.UPSTREAM_CONCURRENCY_LIMIT);
        assertThat(ErrorClassifier.isBulkheadRejection(new RuntimeException(full))).isTrue();
    }

    @Test
    void theBulkheadExceptionIsMatchedByItsExactFullyQualifiedName() {
        // Guards the name constant: fails if Resilience4j renames or moves the class.
        assertThat(ErrorClassifier.BULKHEAD_FULL_EXCEPTION).isEqualTo(
                io.github.resilience4j.bulkhead.BulkheadFullException.class.getName());
        // Same simple name, other package: not a bulkhead rejection, so still a generic 500.
        BulkheadFullException lookalike = new BulkheadFullException();
        assertThat(lookalike.getClass().getSimpleName()).isEqualTo("BulkheadFullException");
        assertThat(ErrorClassifier.isBulkheadRejection(lookalike)).isFalse();
        assertThat(classifier.classify(lookalike)).isEqualTo(GatewayError.GATEWAY_ERROR);
        // Unrelated failures are not bulkhead rejections and keep their classification.
        assertThat(ErrorClassifier.isBulkheadRejection(new ConnectException("refused"))).isFalse();
        assertThat(ErrorClassifier.isBulkheadRejection(new IllegalStateException("Bulkhead 'x' is full"))).isFalse();
        assertThat(ErrorClassifier.isBulkheadRejection(null)).isFalse();
        assertThat(classifier.classify(new ConnectException("refused"))).isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
    }

    @Test
    void bulkheadDetectionTerminatesOnCyclicCauseChains() {
        RuntimeException a = new RuntimeException("a");
        RuntimeException b = new RuntimeException("b", a);
        a.initCause(b);
        assertThat(ErrorClassifier.isBulkheadRejection(a)).isFalse();
    }

    private static io.github.resilience4j.bulkhead.BulkheadFullException bulkheadFull() {
        return io.github.resilience4j.bulkhead.BulkheadFullException.createBulkheadFullException(
                Bulkhead.ofDefaults("orders"));
    }

    /** An unrelated class that happens to have the same simple name as Resilience4j's exception. */
    static final class BulkheadFullException extends RuntimeException {

        BulkheadFullException() {
            super("not from Resilience4j");
        }
    }

    @Test
    void timeoutsAre504() {
        assertThat(classifier.classify(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Response took longer",
                new org.springframework.cloud.gateway.support.TimeoutException("late"))))
                .isEqualTo(GatewayError.UPSTREAM_TIMEOUT);
        assertThat(classifier.classify(new TimeoutException())).isEqualTo(GatewayError.UPSTREAM_TIMEOUT);
        assertThat(classifier.classify(ReadTimeoutException.INSTANCE)).isEqualTo(GatewayError.UPSTREAM_TIMEOUT);
    }

    @Test
    void ssrfRefusalWinsEvenWhenWrappedInAConnectionError() {
        ConnectException wrapped = new ConnectException("resolution failed");
        wrapped.initCause(new BlockedDestinationException(Reason.BLOCKED_ADDRESS));

        assertThat(classifier.classify(wrapped)).isEqualTo(GatewayError.SSRF_BLOCKED);
        assertThat(GatewayError.SSRF_BLOCKED.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    }

    @Test
    void gatewayDetectedClientErrorsKeepTheirStatus() {
        GatewayError error = classifier.classify(new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE));

        assertThat(error.status()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
        assertThat(error.outcome()).isEqualTo(GatewayOutcome.REQUEST_REJECTED);
    }

    @Test
    void anythingElseIsAGenericGatewayError() {
        assertThat(classifier.classify(new IllegalStateException("secret internal detail")))
                .isEqualTo(GatewayError.GATEWAY_ERROR);
        // A "no instance" 503 from Spring Cloud Gateway still counts as unavailable, not as an internal error.
        assertThat(classifier.classify(NotFoundException.create(false, "no instance")))
                .isEqualTo(GatewayError.UPSTREAM_UNAVAILABLE);
    }

    @Test
    void causeChainsWithCyclesTerminate() {
        RuntimeException a = new RuntimeException("a");
        RuntimeException b = new RuntimeException("b", a);
        a.initCause(b);

        assertThat(classifier.classify(a)).isEqualTo(GatewayError.GATEWAY_ERROR);
    }
}
