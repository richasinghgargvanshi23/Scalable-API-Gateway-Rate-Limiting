package com.richasingh.apigateway.admin.client;

import com.richasingh.apigateway.common.model.ClientStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * A client as returned by the management API.
 *
 * @param createdBy id of the administrator who created it, or {@code null} if that administrator was deleted
 * @param version   optimistic-locking version; send it back with an update
 */
public record ClientResponse(
        UUID id,
        String name,
        String description,
        String contactEmail,
        ClientStatus status,
        UUID createdBy,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    static ClientResponse from(Client client) {
        return new ClientResponse(client.getId(), client.getName(), client.getDescription(), client.getContactEmail(),
                client.getStatus(), client.getCreatedBy() == null ? null : client.getCreatedBy().getId(),
                client.getVersion(), client.getCreatedAt(), client.getUpdatedAt());
    }
}
