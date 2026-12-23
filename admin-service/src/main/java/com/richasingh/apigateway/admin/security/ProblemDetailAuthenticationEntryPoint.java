package com.richasingh.apigateway.admin.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.web.AuthenticationEntryPoint;
import tools.jackson.databind.json.JsonMapper;

/**
 * Answers a request without a valid bearer token: {@code 401}, the standard {@code WWW-Authenticate: Bearer}
 * header (set by Spring's {@link BearerTokenAuthenticationEntryPoint}) and a problem-detail body.
 *
 * <p>Spring Security 7.2 adds a {@code resource_metadata} parameter to the challenge, linking to the public
 * RFC 9728 document at {@code /.well-known/oauth-protected-resource} that the resource-server support serves.
 *
 * <p>The body is deliberately generic: it never echoes the token or the validation error.
 */
public class ProblemDetailAuthenticationEntryPoint implements AuthenticationEntryPoint {

    private final BearerTokenAuthenticationEntryPoint bearerEntryPoint = new BearerTokenAuthenticationEntryPoint();
    private final ProblemJsonWriter writer;

    public ProblemDetailAuthenticationEntryPoint(JsonMapper jsonMapper) {
        this.writer = new ProblemJsonWriter(jsonMapper);
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
            AuthenticationException authException) throws IOException {
        bearerEntryPoint.commence(request, response, authException);
        writer.write(request, response, HttpStatus.UNAUTHORIZED,
                "A valid bearer access token is required for this resource");
    }
}
