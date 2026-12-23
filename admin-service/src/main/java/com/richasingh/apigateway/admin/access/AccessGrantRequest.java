package com.richasingh.apigateway.admin.access;

import jakarta.validation.constraints.NotNull;
import java.util.UUID;

/**
 * Grants the client in the URL access to a backend service.
 *
 * @param serviceId the backend service the client may call
 */
public record AccessGrantRequest(@NotNull UUID serviceId) {
}
