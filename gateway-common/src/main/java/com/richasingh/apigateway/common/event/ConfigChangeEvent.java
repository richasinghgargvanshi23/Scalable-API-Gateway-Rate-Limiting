package com.richasingh.apigateway.common.event;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Message published by admin-service on the Redis channel {@value #CHANNEL} after a configuration change has been
 * committed. Gateways use it to evict caches and reload configuration (Phase 7).
 *
 * <p>{@link #version} is the value of the Redis counter {@value #VERSION_KEY} after the change. A gateway that sees
 * the counter move without having received the matching message knows it missed an event and reloads everything.
 *
 * <p>The message never contains an API key, only (for {@link ConfigChangeType#API_KEY_REVOKED}) the key's id and
 * its HMAC hash, which is what gateway caches are keyed by.
 *
 * @param type       what changed
 * @param version    configuration version after this change
 * @param clientId   affected client, if any
 * @param serviceId  affected backend service, if any
 * @param apiKeyId   revoked key, for {@code API_KEY_REVOKED}
 * @param apiKeyHash hash of the revoked key, for {@code API_KEY_REVOKED}
 * @param occurredAt when the event was published
 */
public record ConfigChangeEvent(
        ConfigChangeType type,
        long version,
        UUID clientId,
        UUID serviceId,
        UUID apiKeyId,
        String apiKeyHash,
        Instant occurredAt) {

    /** Redis pub/sub channel carrying these events. */
    public static final String CHANNEL = "apigw:config-events";

    /** Redis counter incremented once per published change. */
    public static final String VERSION_KEY = "apigw:config:version";

    public ConfigChangeEvent {
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(occurredAt, "occurredAt must not be null");
    }
}
