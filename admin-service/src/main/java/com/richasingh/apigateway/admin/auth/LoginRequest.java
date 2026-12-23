package com.richasingh.apigateway.admin.auth;

import com.richasingh.apigateway.admin.shared.security.PasswordPolicy;
import com.richasingh.apigateway.admin.shared.validation.MaxUtf8Bytes;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /api/v1/auth/login}.
 *
 * @param username login name (case-insensitive)
 * @param password at most 72 bytes in UTF-8 (BCrypt's limit), checked as bytes, not characters
 */
public record LoginRequest(
        @NotBlank @Size(max = 50) String username,
        @NotBlank @MaxUtf8Bytes(PasswordPolicy.MAX_BYTES) String password) {

    /** Never print the password. */
    @Override
    public String toString() {
        return "LoginRequest[username=" + username + ", password=****]";
    }
}
