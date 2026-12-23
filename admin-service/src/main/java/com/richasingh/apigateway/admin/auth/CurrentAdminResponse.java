package com.richasingh.apigateway.admin.auth;

import java.time.Instant;
import java.util.List;

/**
 * The caller's identity, read from their validated access token.
 *
 * @param id        administrator id ({@code sub} claim)
 * @param username  login name
 * @param roles     roles, for example {@code ["ADMIN"]}
 * @param expiresAt when the token expires
 */
public record CurrentAdminResponse(String id, String username, List<String> roles, Instant expiresAt) {
}
