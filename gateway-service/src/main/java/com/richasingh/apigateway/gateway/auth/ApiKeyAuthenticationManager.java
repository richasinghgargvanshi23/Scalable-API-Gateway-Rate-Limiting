package com.richasingh.apigateway.gateway.auth;

import com.richasingh.apigateway.common.apikey.ApiKeyGenerator;
import com.richasingh.apigateway.common.apikey.ApiKeyHasher;
import com.richasingh.apigateway.common.model.ApiKeyStatus;
import com.richasingh.apigateway.common.model.ClientStatus;
import com.richasingh.apigateway.gateway.clientcontext.ApiKeyCredential;
import com.richasingh.apigateway.gateway.clientcontext.ClientPrincipal;
import com.richasingh.apigateway.gateway.web.GatewayError;
import java.time.Clock;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import reactor.core.publisher.Mono;

/**
 * Decides whether a presented API key is accepted (architecture section 7.2):
 *
 * <ol>
 *   <li>A value that cannot be a generated key ({@code agw_} + 43 Base64URL characters) is rejected without any I/O
 *       ({@code AUTH_MISSING}).</li>
 *   <li>The key is hashed with {@code HMAC-SHA256(pepper, key)}, the same {@link ApiKeyHasher} admin-service uses.
 *       Only the hash is used from here on.</li>
 *   <li>A key already cached as active skips the throttle, so legitimate clients are never slowed by Redis or
 *       locked out by someone else's failures. Otherwise, an address over the failed-attempt limit gets 429.</li>
 *   <li>The credential is looked up (cache, then one indexed query). Unknown, revoked and expired keys are all
 *       {@code AUTH_INVALID} with an identical response, and count as a failed attempt. Expiry is compared with the
 *       current time on every request.</li>
 *   <li>A valid key of a suspended client gets 403 {@code CLIENT_SUSPENDED}.</li>
 *   <li>If the credential cannot be read (database down or too slow), the request fails closed with 503.</li>
 * </ol>
 *
 * <p>Nothing here logs or returns the key or its hash; log lines name the key id only for keys that exist.
 */
public class ApiKeyAuthenticationManager implements ReactiveAuthenticationManager {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthenticationManager.class);

    private final ApiKeyHasher hasher;
    private final CredentialCache credentials;
    private final AuthFailureThrottle throttle;
    private final Clock clock;

    public ApiKeyAuthenticationManager(ApiKeyHasher hasher, CredentialCache credentials, AuthFailureThrottle throttle,
                                       Clock clock) {
        this.hasher = hasher;
        this.credentials = credentials;
        this.throttle = throttle;
        this.clock = clock;
    }

    @Override
    public Mono<Authentication> authenticate(Authentication authentication) {
        if (!(authentication instanceof ApiKeyAuthenticationToken token)) {
            return Mono.empty();
        }
        String apiKey = token.apiKey();
        if (!ApiKeyGenerator.isWellFormed(apiKey)) {
            return Mono.error(new ApiKeyAuthenticationException(GatewayError.AUTH_MISSING));
        }
        String keyHash = hasher.hash(apiKey);
        String address = token.clientAddress();

        Optional<ApiKeyCredential> cached = credentials.peek(keyHash).filter(this::isUsable);
        if (cached.isPresent()) {
            return decide(cached, address);
        }
        return throttle.blockedFor(address)
                .flatMap(retryAfter -> {
                    log.debug("Authentication attempt throttled: address={}", address);
                    return Mono.<Authentication>error(
                            new ApiKeyAuthenticationException(GatewayError.AUTH_THROTTLED, retryAfter, null));
                })
                .switchIfEmpty(Mono.defer(() -> credentials.find(keyHash)
                        .onErrorMap(failure -> !(failure instanceof AuthenticationException),
                                failure -> new ApiKeyAuthenticationException(GatewayError.AUTH_UNAVAILABLE, null,
                                        failure))
                        .flatMap(found -> decide(found, address))));
    }

    private Mono<Authentication> decide(Optional<ApiKeyCredential> found, String address) {
        if (found.isEmpty()) {
            log.debug("Unknown API key presented: address={}", address);
            return rejectInvalid(address);
        }
        ApiKeyCredential credential = found.get();
        if (credential.keyStatus() != ApiKeyStatus.ACTIVE) {
            log.info("Revoked API key presented: apiKeyId={} clientId={}", credential.apiKeyId(),
                    credential.clientId());
            return rejectInvalid(address);
        }
        if (isExpired(credential)) {
            log.info("Expired API key presented: apiKeyId={} clientId={}", credential.apiKeyId(),
                    credential.clientId());
            return rejectInvalid(address);
        }
        if (credential.clientStatus() != ClientStatus.ACTIVE) {
            log.info("API key of a suspended client presented: apiKeyId={} clientId={}", credential.apiKeyId(),
                    credential.clientId());
            return Mono.error(new ApiKeyAuthenticationException(GatewayError.CLIENT_SUSPENDED));
        }
        return Mono.just(ApiKeyAuthenticationToken.authenticated(
                new ClientPrincipal(credential.clientId(), credential.apiKeyId())));
    }

    private Mono<Authentication> rejectInvalid(String address) {
        return throttle.recordFailure(address)
                .then(Mono.error(new ApiKeyAuthenticationException(GatewayError.AUTH_INVALID)));
    }

    /** Active key of an active client that has not expired: the only state that may skip the throttle. */
    private boolean isUsable(ApiKeyCredential credential) {
        return credential.keyStatus() == ApiKeyStatus.ACTIVE && credential.clientStatus() == ClientStatus.ACTIVE
                && !isExpired(credential);
    }

    private boolean isExpired(ApiKeyCredential credential) {
        return credential.expiresAt() != null && !clock.instant().isBefore(credential.expiresAt());
    }
}
