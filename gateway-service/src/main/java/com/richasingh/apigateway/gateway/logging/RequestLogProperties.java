package com.richasingh.apigateway.gateway.logging;

import java.net.InetAddress;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Request-log persistence (architecture section 4.4), {@code gateway.request-log.*}.
 *
 * <p>Persistence is best effort: records wait in a bounded in-memory buffer until they are written, so a crash, a
 * kill, a long database outage or an overflow loses them. The application log line written for every request is
 * the complete record.
 *
 * @param enabled             whether records are written to {@code request_logs} at all
 * @param instanceId          stored in {@code gateway_instance}; empty means the host name
 * @param bufferCapacity      records waiting to be written; when full, the oldest record is dropped and counted
 * @param batchSize           records per insert; a batch is written as soon as this many are waiting
 * @param flushInterval       a partial batch is written at the latest after this time
 * @param insertTimeout       longest wait for one insert before it counts as failed (and is retried)
 * @param retryInitialBackoff first wait before retrying a failed batch; doubled after each failure
 * @param retryMaxBackoff     longest wait between retries
 * @param shutdownTimeout     how long shutdown may spend writing what is still buffered
 */
@ConfigurationProperties("gateway.request-log")
public record RequestLogProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("") String instanceId,
        @DefaultValue("10000") int bufferCapacity,
        @DefaultValue("500") int batchSize,
        @DefaultValue("1s") Duration flushInterval,
        @DefaultValue("10s") Duration insertTimeout,
        @DefaultValue("1s") Duration retryInitialBackoff,
        @DefaultValue("30s") Duration retryMaxBackoff,
        @DefaultValue("10s") Duration shutdownTimeout) {

    static final int MAX_BUFFER_CAPACITY = 1_000_000;
    static final int MAX_BATCH_SIZE = 5_000;

    public RequestLogProperties {
        instanceId = instanceId == null || instanceId.isBlank() ? hostName() : instanceId.strip();
        if (instanceId.length() > RequestLogEntry.MAX_NAME_LENGTH) {
            instanceId = instanceId.substring(0, RequestLogEntry.MAX_NAME_LENGTH);
        }
        if (bufferCapacity < 1 || bufferCapacity > MAX_BUFFER_CAPACITY) {
            throw new IllegalArgumentException(
                    "gateway.request-log.buffer-capacity must be between 1 and " + MAX_BUFFER_CAPACITY);
        }
        if (batchSize < 1 || batchSize > MAX_BATCH_SIZE || batchSize > bufferCapacity) {
            throw new IllegalArgumentException("gateway.request-log.batch-size must be between 1 and "
                    + MAX_BATCH_SIZE + " and not larger than buffer-capacity");
        }
        requirePositive(flushInterval, "flush-interval");
        requirePositive(insertTimeout, "insert-timeout");
        requirePositive(retryInitialBackoff, "retry-initial-backoff");
        requirePositive(retryMaxBackoff, "retry-max-backoff");
        requirePositive(shutdownTimeout, "shutdown-timeout");
        if (retryMaxBackoff.compareTo(retryInitialBackoff) < 0) {
            throw new IllegalArgumentException(
                    "gateway.request-log.retry-max-backoff must not be shorter than retry-initial-backoff");
        }
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("gateway.request-log." + name + " must be positive");
        }
    }

    private static String hostName() {
        try {
            String name = InetAddress.getLocalHost().getHostName();
            return name == null || name.isBlank() ? "gateway" : name;
        } catch (Exception ex) {
            return "gateway";
        }
    }
}
