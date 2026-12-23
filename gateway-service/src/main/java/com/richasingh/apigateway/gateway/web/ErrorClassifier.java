package com.richasingh.apigateway.gateway.web;

import com.richasingh.apigateway.gateway.ssrf.BlockedDestinationException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.netty.channel.unix.Errors;
import io.netty.handler.timeout.TimeoutException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.UnresolvedAddressException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import org.springframework.cloud.gateway.support.ServiceUnavailableException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import reactor.netty.http.client.PrematureCloseException;
import reactor.netty.internal.shaded.reactor.pool.PoolAcquireTimeoutException;

/**
 * Maps a failure on the request path to a {@link GatewayError} (architecture section 4.2). The cause chain is
 * searched, because Reactor Netty and Spring Cloud Gateway wrap the original exception. More specific causes win:
 * an SSRF refusal is reported as such even when it surfaced as a connection error.
 *
 * <p>The backend counts as unavailable (503) both when the connection cannot be opened (refused, unreachable,
 * unknown host, connect timeout) and when an open connection is lost before the backend's response arrived (reset,
 * closed early, broken pipe), for example a pooled keep-alive connection to a backend that has just stopped. Which
 * of the two a stopped backend produces depends on timing, so both get the same answer. The classification only
 * decides the response while it is still uncommitted; {@link ErrorBoundaryWebFilter} never rewrites a committed one.
 */
@Component
public class ErrorClassifier {

    public GatewayError classify(Throwable failure) {
        GatewayRejectionException rejection = findCause(failure, GatewayRejectionException.class);
        if (rejection != null) {
            return rejection.error();
        }
        if (findCause(failure, BlockedDestinationException.class) != null) {
            return GatewayError.SSRF_BLOCKED;
        }
        if (isBulkheadRejection(failure)) {
            return GatewayError.UPSTREAM_CONCURRENCY_LIMIT;
        }
        // Before the timeout check: waiting too long for a pooled connection is a TimeoutException subclass, but it
        // means the backend is saturated (unavailable), not that it answered too slowly.
        if (findCause(failure, PoolAcquireTimeoutException.class) != null) {
            return GatewayError.UPSTREAM_UNAVAILABLE;
        }
        if (isTimeout(failure)) {
            return GatewayError.UPSTREAM_TIMEOUT;
        }
        if (isUnavailable(failure)) {
            return GatewayError.UPSTREAM_UNAVAILABLE;
        }
        ResponseStatusException status = findCause(failure, ResponseStatusException.class);
        if (status != null) {
            return fromStatus(status.getStatusCode());
        }
        return GatewayError.GATEWAY_ERROR;
    }

    private static boolean isTimeout(Throwable failure) {
        return findCause(failure, java.util.concurrent.TimeoutException.class) != null
                || findCause(failure, org.springframework.cloud.gateway.support.TimeoutException.class) != null
                || findCause(failure, TimeoutException.class) != null
                || hasStatus(failure, HttpStatus.GATEWAY_TIMEOUT);
    }

    private static boolean isUnavailable(Throwable failure) {
        // ConnectException covers "connection refused" and Netty's ConnectTimeoutException.
        return findCause(failure, ConnectException.class) != null
                || findCause(failure, NoRouteToHostException.class) != null
                || findCause(failure, UnknownHostException.class) != null
                || findCause(failure, UnresolvedAddressException.class) != null
                || isConnectionLost(failure)
                || findCause(failure, CallNotPermittedException.class) != null
                // Thrown by the circuit-breaker filter for an open circuit; carries @ResponseStatus, not a status.
                || findCause(failure, ServiceUnavailableException.class) != null
                || hasStatus(failure, HttpStatus.SERVICE_UNAVAILABLE);
    }

    /**
     * An established connection failed at the transport level: Reactor Netty's "connection prematurely closed"
     * ({@link PrematureCloseException}), a JDK socket error such as "Connection reset" or "Broken pipe" (any
     * {@link SocketException}; its subclasses {@link ConnectException} and {@link NoRouteToHostException} are
     * connection failures too), Netty's native-transport equivalent on Linux ({@link Errors.NativeIoException}, for
     * example "Connection reset by peer"), or a write to an already closed channel. Matched by type, never by
     * message text, and any other {@code IOException} remains an unexpected {@code GATEWAY_ERROR}.
     */
    private static boolean isConnectionLost(Throwable failure) {
        return findCause(failure, PrematureCloseException.class) != null
                || findCause(failure, SocketException.class) != null
                || findCause(failure, Errors.NativeIoException.class) != null
                || findCause(failure, ClosedChannelException.class) != null;
    }

    private static boolean hasStatus(Throwable failure, HttpStatus expected) {
        ResponseStatusException status = findCause(failure, ResponseStatusException.class);
        return status != null && status.getStatusCode().value() == expected.value();
    }

    private static GatewayError fromStatus(HttpStatusCode code) {
        if (code.value() == HttpStatus.NOT_FOUND.value()) {
            return GatewayError.ROUTE_NOT_FOUND;
        }
        if (code.is4xxClientError()) {
            HttpStatus status = HttpStatus.resolve(code.value());
            return GatewayError.badRequest(status == null ? HttpStatus.BAD_REQUEST : status);
        }
        return GatewayError.GATEWAY_ERROR;
    }

    /**
     * Fully qualified name of the exception a full Resilience4j bulkhead raises. The class is matched by this exact
     * name because {@code resilience4j-bulkhead} is only a runtime dependency of the gateway (it arrives through
     * {@code resilience4j-reactor}), so the type cannot be referenced at compile time without changing the POM. A
     * unit test creates the real exception, so a rename in a future Resilience4j version fails the build.
     */
    static final String BULKHEAD_FULL_EXCEPTION = "io.github.resilience4j.bulkhead.BulkheadFullException";

    /**
     * Whether the failure is, or is caused by, a rejection by a full bulkhead: a throwable in the cause chain (or
     * suppressed by one) whose class, or one of its superclasses, has exactly the name
     * {@link #BULKHEAD_FULL_EXCEPTION}. A class that merely has the same simple name in another package does not
     * match. Cycle-safe.
     */
    public static boolean isBulkheadRejection(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = failure; current != null && seen.add(current); current = current.getCause()) {
            if (isBulkheadFull(current)) {
                return true;
            }
            for (Throwable suppressed : current.getSuppressed()) {
                if (isBulkheadFull(suppressed)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isBulkheadFull(Throwable throwable) {
        for (Class<?> type = throwable.getClass(); type != null; type = type.getSuperclass()) {
            if (BULKHEAD_FULL_EXCEPTION.equals(type.getName())) {
                return true;
            }
        }
        return false;
    }

    /** First throwable of the given type in the cause chain (cycle-safe), or {@code null}. */
    static <T extends Throwable> T findCause(Throwable failure, Class<T> type) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = failure; current != null && seen.add(current); current = current.getCause()) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            for (Throwable suppressed : current.getSuppressed()) {
                if (type.isInstance(suppressed)) {
                    return type.cast(suppressed);
                }
            }
        }
        return null;
    }

}
