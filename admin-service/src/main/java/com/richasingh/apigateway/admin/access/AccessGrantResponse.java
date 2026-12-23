package com.richasingh.apigateway.admin.access;

import java.time.Instant;
import java.util.UUID;

/**
 * One access grant: the client may call the backend service.
 *
 * @param grantedBy id of the administrator who granted it, or {@code null} if unknown or since deleted
 */
public record AccessGrantResponse(UUID clientId, UUID serviceId, Instant grantedAt, UUID grantedBy) {

    static AccessGrantResponse from(ClientServiceAccess grant) {
        return new AccessGrantResponse(grant.getId().getClientId(), grant.getId().getServiceId(),
                grant.getGrantedAt(), grant.getGrantedBy() == null ? null : grant.getGrantedBy().getId());
    }
}
