package com.richasingh.apigateway.gateway.auth;

import com.richasingh.apigateway.gateway.clientcontext.ClientPrincipal;
import java.util.List;
import java.util.Objects;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/**
 * Spring Security token for API-key authentication.
 *
 * <ul>
 *   <li><b>Before authentication</b> it carries the presented key (possibly {@code null} when the header was
 *       repeated or empty) and the caller's address for the failed-attempt throttle.</li>
 *   <li><b>After authentication</b> it carries only the {@link ClientPrincipal}; the key is not kept.</li>
 * </ul>
 *
 * <p>{@link #toString()} never prints the key.
 */
public final class ApiKeyAuthenticationToken extends AbstractAuthenticationToken {

    private static final List<GrantedAuthority> API_CLIENT = List.of(new SimpleGrantedAuthority("ROLE_API_CLIENT"));

    private transient String apiKey;
    private final String clientAddress;
    private final ClientPrincipal principal;

    private ApiKeyAuthenticationToken(String apiKey, String clientAddress, ClientPrincipal principal) {
        super(principal == null ? List.of() : API_CLIENT);
        this.apiKey = apiKey;
        this.clientAddress = clientAddress;
        this.principal = principal;
        super.setAuthenticated(principal != null);
    }

    /**
     * @param apiKey        the header value, or {@code null} if it cannot be a single key
     * @param clientAddress the caller's socket address (not a forwarded header)
     */
    public static ApiKeyAuthenticationToken unauthenticated(String apiKey, String clientAddress) {
        return new ApiKeyAuthenticationToken(apiKey, Objects.requireNonNull(clientAddress, "clientAddress"), null);
    }

    public static ApiKeyAuthenticationToken authenticated(ClientPrincipal principal) {
        return new ApiKeyAuthenticationToken(null, null, Objects.requireNonNull(principal, "principal"));
    }

    /** The presented key; {@code null} after authentication or when no single key was presented. */
    String apiKey() {
        return apiKey;
    }

    String clientAddress() {
        return clientAddress;
    }

    /** The authenticated client; {@code null} before authentication. */
    public ClientPrincipal clientPrincipal() {
        return principal;
    }

    @Override
    public Object getCredentials() {
        return apiKey;
    }

    @Override
    public Object getPrincipal() {
        return principal;
    }

    @Override
    public String getName() {
        return principal == null ? "" : principal.clientId().toString();
    }

    /** Authentication state is fixed at construction; it can only be cleared. */
    @Override
    public void setAuthenticated(boolean authenticated) {
        if (authenticated) {
            throw new IllegalArgumentException("Use ApiKeyAuthenticationToken.authenticated(...)");
        }
        super.setAuthenticated(false);
    }

    @Override
    public void eraseCredentials() {
        super.eraseCredentials();
        apiKey = null;
    }

    @Override
    public boolean equals(Object other) {
        return this == other;
    }

    @Override
    public int hashCode() {
        return System.identityHashCode(this);
    }

    @Override
    public String toString() {
        return "ApiKeyAuthenticationToken[authenticated=" + isAuthenticated() + ", client="
                + (principal == null ? "-" : principal.clientId()) + ", apiKey=****]";
    }
}
