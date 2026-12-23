package com.richasingh.apigateway.gateway.logging;

import com.richasingh.apigateway.common.model.RequestOutcome;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * One row of {@code request_logs}. It contains only allowlisted, non-sensitive fields: no headers, no query
 * strings, no bodies and no API key material (only the key's id after successful authentication).
 *
 * <p>{@code logId} is the record's own identity (a UUIDv7 created once by the gateway, before buffering). Every
 * retry of a batch sends the same ids and the insert ignores ids that already exist, so a retry never duplicates a
 * row. {@code requestId} is not unique: a client may send the same {@code X-Request-Id} twice.
 *
 * <p>Nullable fields: {@code clientId}, {@code apiKeyId} (unauthenticated requests), {@code serviceId},
 * {@code routeId} (no route matched) and {@code clientIp}.
 *
 * <p>The constructor rejects every value a {@code request_logs} constraint would reject, so a bad row is caught
 * when it is created instead of failing a batch insert later. {@link #normaliseMethod} and {@link #normalisePath}
 * turn raw request values into acceptable ones.
 */
public record RequestLogEntry(
        UUID logId,
        UUID requestId,
        UUID clientId,
        UUID apiKeyId,
        UUID serviceId,
        String routeId,
        String method,
        String path,
        int statusCode,
        RequestOutcome outcome,
        int latencyMs,
        boolean rateLimitDegraded,
        String clientIp,
        String gatewayInstance,
        Instant createdAt) {

    /** Same limit as the {@code request_logs.path} column. */
    public static final int MAX_PATH_LENGTH = 2048;
    /** Same limit as the {@code route_id} and {@code gateway_instance} columns. */
    public static final int MAX_NAME_LENGTH = 64;
    /** Stored for a method the {@code ck_request_logs_method_format} constraint would reject. */
    public static final String OTHER_METHOD = "OTHER";

    private static final Pattern METHOD = Pattern.compile("[A-Z]{1,10}");

    public RequestLogEntry {
        Objects.requireNonNull(logId, "logId must not be null");
        Objects.requireNonNull(requestId, "requestId must not be null");
        Objects.requireNonNull(method, "method must not be null");
        Objects.requireNonNull(path, "path must not be null");
        Objects.requireNonNull(outcome, "outcome must not be null");
        Objects.requireNonNull(gatewayInstance, "gatewayInstance must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        if (!Uuid7.isUuid7(logId)) {
            throw new IllegalArgumentException("logId must be a version 7 UUID");
        }
        if (!METHOD.matcher(method).matches()) {
            throw new IllegalArgumentException("method must be 1 to 10 upper-case letters");
        }
        if (path.isEmpty() || path.length() > MAX_PATH_LENGTH || path.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("path length must be between 1 and " + MAX_PATH_LENGTH
                    + " without NUL characters");
        }
        if (statusCode < 100 || statusCode > 599) {
            throw new IllegalArgumentException("statusCode must be between 100 and 599");
        }
        if (latencyMs < 0) {
            throw new IllegalArgumentException("latencyMs must not be negative");
        }
        if (routeId != null && routeId.length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException("routeId must be at most " + MAX_NAME_LENGTH + " characters");
        }
        if (gatewayInstance.isEmpty() || gatewayInstance.length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException("gatewayInstance must be 1 to " + MAX_NAME_LENGTH + " characters");
        }
    }

    /** The method as stored: unchanged if the column accepts it, otherwise {@value #OTHER_METHOD}. */
    public static String normaliseMethod(String method) {
        return method != null && METHOD.matcher(method).matches() ? method : OTHER_METHOD;
    }

    /**
     * The path as stored: control characters (including NUL, which PostgreSQL text cannot hold) replaced by
     * {@code _}, at most {@value #MAX_PATH_LENGTH} characters, never empty. The query string is never part of it.
     */
    public static String normalisePath(String path) {
        if (path == null || path.isEmpty()) {
            return "/";
        }
        int length = Math.min(path.length(), MAX_PATH_LENGTH);
        StringBuilder out = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            char c = path.charAt(i);
            out.append(Character.isISOControl(c) ? '_' : c);
        }
        // Do not end on half of a surrogate pair after truncation.
        if (Character.isHighSurrogate(out.charAt(out.length() - 1))) {
            out.setCharAt(out.length() - 1, '_');
        }
        return out.toString();
    }
}
