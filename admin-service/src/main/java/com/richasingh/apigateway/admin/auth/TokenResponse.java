package com.richasingh.apigateway.admin.auth;

/**
 * Successful login response.
 *
 * @param accessToken the signed JWT, sent as {@code Authorization: Bearer <token>}
 * @param tokenType   always {@code Bearer}
 * @param expiresIn   token lifetime in seconds
 */
public record TokenResponse(String accessToken, String tokenType, long expiresIn) {

    public static TokenResponse bearer(JwtTokenService.IssuedToken token) {
        return new TokenResponse(token.value(), "Bearer", token.ttl().toSeconds());
    }

    /** Never print the token. */
    @Override
    public String toString() {
        return "TokenResponse[accessToken=****, tokenType=" + tokenType + ", expiresIn=" + expiresIn + "]";
    }
}
