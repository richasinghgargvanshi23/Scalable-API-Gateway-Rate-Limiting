package com.richasingh.apigateway.common.model;

/**
 * Lifecycle state of an API client. Stored as text in {@code clients.status}.
 */
public enum ClientStatus {

    /** The client may call the services it has been granted. */
    ACTIVE,

    /** All of the client's requests are rejected with 403, whatever key they use. */
    SUSPENDED
}
