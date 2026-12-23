package com.richasingh.apigateway.common.event;

/**
 * Kinds of configuration change announced on the {@link ConfigChangeEvent#CHANNEL} channel. Each tells the gateway
 * which in-memory data to reload or evict.
 */
public enum ConfigChangeType {

    /** A backend service (route) was created, changed or deleted. */
    ROUTES_CHANGED,

    /** An API key was revoked; the event carries the key id and its hash so caches can evict it. */
    API_KEY_REVOKED,

    /** A client was changed, suspended, re-activated or deleted (deletion also removes its keys). */
    CLIENT_CHANGED,

    /** A rate-limit policy was created, changed or deleted. */
    RATE_LIMITS_CHANGED,

    /** A client-to-service access grant was added or removed. */
    ACCESS_CHANGED
}
