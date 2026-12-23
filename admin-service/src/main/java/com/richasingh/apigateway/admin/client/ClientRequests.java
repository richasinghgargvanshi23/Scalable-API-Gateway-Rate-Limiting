package com.richasingh.apigateway.admin.client;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * Request bodies of the client management API. Only these fields can be set: status, owner and timestamps are
 * controlled by the service.
 */
public final class ClientRequests {

    private ClientRequests() {
    }

    /**
     * @param name         unique display name (case-insensitive), 1-100 characters
     * @param description  optional, up to 500 characters
     * @param contactEmail optional contact address
     */
    public record Create(
            @NotBlank @Size(max = 100) String name,
            @Size(max = 500) String description,
            @Email @Size(max = 254) String contactEmail) {
    }

    /**
     * Full replacement of the descriptive fields.
     *
     * @param version the {@code version} returned by the last read; a different current version gives 409
     */
    public record Update(
            @NotBlank @Size(max = 100) String name,
            @Size(max = 500) String description,
            @Email @Size(max = 254) String contactEmail,
            @NotNull @PositiveOrZero Long version) {
    }
}
