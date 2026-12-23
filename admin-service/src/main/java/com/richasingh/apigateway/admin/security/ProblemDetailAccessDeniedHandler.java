package com.richasingh.apigateway.admin.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.server.resource.web.access.BearerTokenAccessDeniedHandler;
import org.springframework.security.web.access.AccessDeniedHandler;
import tools.jackson.databind.json.JsonMapper;

/**
 * Answers an authenticated request that lacks the required role: {@code 403}, the standard
 * {@code WWW-Authenticate} header (set by Spring's {@link BearerTokenAccessDeniedHandler}) and a problem-detail body.
 */
public class ProblemDetailAccessDeniedHandler implements AccessDeniedHandler {

    private final BearerTokenAccessDeniedHandler bearerHandler = new BearerTokenAccessDeniedHandler();
    private final ProblemJsonWriter writer;

    public ProblemDetailAccessDeniedHandler(JsonMapper jsonMapper) {
        this.writer = new ProblemJsonWriter(jsonMapper);
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response,
            AccessDeniedException accessDeniedException) throws IOException {
        bearerHandler.handle(request, response, accessDeniedException);
        writer.write(request, response, HttpStatus.FORBIDDEN,
                "Your role does not allow this operation");
    }
}
