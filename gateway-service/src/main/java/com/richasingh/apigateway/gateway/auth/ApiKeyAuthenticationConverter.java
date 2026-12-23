package com.richasingh.apigateway.gateway.auth;

import com.richasingh.apigateway.gateway.web.ClientAddressResolver;
import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.server.authentication.ServerAuthenticationConverter;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Reads the API key from the {@code X-API-Key} header (the only place a key is accepted: never a query parameter
 * or cookie, so keys do not end up in access logs or browser history).
 *
 * <ul>
 *   <li>No header: empty, and the request is rejected later as unauthenticated ({@code AUTH_MISSING}).</li>
 *   <li>The header repeated: a token without a key, rejected as malformed, so a proxy that keeps only the first or
 *       the last value can never disagree with the gateway about which key was used.</li>
 * </ul>
 *
 * <p>The caller's address for the failed-attempt throttle comes from {@link ClientAddressResolver}: the TCP peer
 * address, unless the peer is an explicitly configured trusted proxy (Phase 11), in which case the client address
 * that proxy reported in {@code X-Forwarded-For}. A forwarding header from any other caller is ignored, so it cannot
 * be used to dodge the throttle.
 */
public class ApiKeyAuthenticationConverter implements ServerAuthenticationConverter {

    public static final String API_KEY_HEADER = "X-API-Key";

    static final String UNKNOWN_ADDRESS = "unknown";

    private final ClientAddressResolver clientAddresses;

    /** Trusts no proxy: the throttle always uses the TCP peer address. */
    public ApiKeyAuthenticationConverter() {
        this(ClientAddressResolver.peerOnly());
    }

    public ApiKeyAuthenticationConverter(ClientAddressResolver clientAddresses) {
        this.clientAddresses = clientAddresses;
    }

    @Override
    public Mono<Authentication> convert(ServerWebExchange exchange) {
        List<String> values = exchange.getRequest().getHeaders().getOrEmpty(API_KEY_HEADER);
        if (values.isEmpty()) {
            return Mono.empty();
        }
        String apiKey = values.size() == 1 ? values.getFirst() : null;
        return Mono.just(ApiKeyAuthenticationToken.unauthenticated(apiKey, clientAddress(exchange)));
    }

    String clientAddress(ServerWebExchange exchange) {
        String address = clientAddresses.clientAddress(exchange.getRequest());
        return address == null ? UNKNOWN_ADDRESS : address;
    }
}
