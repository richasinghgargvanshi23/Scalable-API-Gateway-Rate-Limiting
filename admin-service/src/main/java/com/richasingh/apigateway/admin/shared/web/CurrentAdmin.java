package com.richasingh.apigateway.admin.shared.web;

import java.util.Optional;
import java.util.UUID;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Reads the authenticated administrator's id from the validated access token ({@code sub} claim).
 */
public final class CurrentAdmin {

    private CurrentAdmin() {
    }

    /**
     * @return the administrator id, or empty if the subject is not a UUID (tokens are issued by this service with a
     *         UUID subject, so this only happens for tokens signed with the same secret by something else)
     */
    public static Optional<UUID> idOf(Jwt jwt) {
        if (jwt == null || jwt.getSubject() == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(jwt.getSubject()));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }
}
