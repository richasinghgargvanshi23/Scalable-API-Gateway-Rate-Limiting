package com.richasingh.apigateway.gateway.auth;

import com.richasingh.apigateway.gateway.web.GatewayError;
import com.richasingh.apigateway.gateway.web.GatewayRejectionException;
import java.time.Duration;
import java.util.Objects;
import org.springframework.security.core.AuthenticationException;

/**
 * Why an API key was not accepted, as the {@link GatewayError} the client receives. The message is the fixed error
 * code; it never contains the key.
 */
public final class ApiKeyAuthenticationException extends AuthenticationException {

    private final transient GatewayError error;
    private final transient Duration retryAfter;

    ApiKeyAuthenticationException(GatewayError error) {
        this(error, null, null);
    }

    ApiKeyAuthenticationException(GatewayError error, Duration retryAfter, Throwable cause) {
        super(Objects.requireNonNull(error, "error").code(), cause);
        this.error = error;
        this.retryAfter = retryAfter;
    }

    public GatewayError error() {
        return error;
    }

    /** The rejection the error boundary renders. */
    public GatewayRejectionException toRejection() {
        return new GatewayRejectionException(error, retryAfter, getCause());
    }
}
