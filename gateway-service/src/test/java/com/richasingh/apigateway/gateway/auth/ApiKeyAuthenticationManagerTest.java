package com.richasingh.apigateway.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.common.apikey.ApiKeyGenerator;
import com.richasingh.apigateway.common.apikey.ApiKeyHasher;
import com.richasingh.apigateway.common.model.ApiKeyStatus;
import com.richasingh.apigateway.common.model.ClientStatus;
import com.richasingh.apigateway.gateway.clientcontext.ApiKeyCredential;
import com.richasingh.apigateway.gateway.web.GatewayError;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** Every decision of the API-key authentication manager, with the cache and throttle replaced by mocks. */
class ApiKeyAuthenticationManagerTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final String ADDRESS = "203.0.113.7";

    private final ApiKeyHasher hasher = new ApiKeyHasher(new byte[32]);
    private final CredentialCache credentials = mock(CredentialCache.class);
    private final AuthFailureThrottle throttle = mock(AuthFailureThrottle.class);
    private final ApiKeyAuthenticationManager manager = new ApiKeyAuthenticationManager(hasher, credentials, throttle,
            Clock.fixed(NOW, ZoneOffset.UTC));

    private final String apiKey = new ApiKeyGenerator().generate().value();
    private final String keyHash = hasher.hash(apiKey);
    private final UUID clientId = UUID.randomUUID();
    private final UUID apiKeyId = UUID.randomUUID();

    @BeforeEach
    void notThrottledByDefault() {
        when(credentials.peek(anyString())).thenReturn(Optional.empty());
        when(throttle.blockedFor(anyString())).thenReturn(Mono.empty());
        when(throttle.recordFailure(anyString())).thenReturn(Mono.empty());
    }

    private Mono<Authentication> authenticate(String key) {
        return manager.authenticate(ApiKeyAuthenticationToken.unauthenticated(key, ADDRESS));
    }

    private ApiKeyCredential credential(ApiKeyStatus keyStatus, Instant expiresAt, ClientStatus clientStatus) {
        return new ApiKeyCredential(apiKeyId, clientId, keyStatus, expiresAt, clientStatus);
    }

    private void stored(ApiKeyCredential credential) {
        when(credentials.find(keyHash)).thenReturn(Mono.just(Optional.ofNullable(credential)));
    }

    private static void rejectedWith(Mono<Authentication> result, GatewayError expected) {
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOfSatisfying(ApiKeyAuthenticationException.class,
                                failure -> assertThat(failure.error()).isEqualTo(expected)))
                .verify(Duration.ofSeconds(5));
    }

    @Test
    void anActiveKeyOfAnActiveClientIsAccepted() {
        stored(credential(ApiKeyStatus.ACTIVE, null, ClientStatus.ACTIVE));

        StepVerifier.create(authenticate(apiKey))
                .assertNext(authentication -> {
                    assertThat(authentication.isAuthenticated()).isTrue();
                    ApiKeyAuthenticationToken token = (ApiKeyAuthenticationToken) authentication;
                    assertThat(token.clientPrincipal().clientId()).isEqualTo(clientId);
                    assertThat(token.clientPrincipal().apiKeyId()).isEqualTo(apiKeyId);
                    assertThat(token.getCredentials()).isNull();
                    assertThat(token.toString()).doesNotContain(apiKey).doesNotContain(keyHash);
                })
                .verifyComplete();
        verify(throttle, never()).recordFailure(anyString());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"agw_short", "not-a-key", " agw_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "AGW_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "agw_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA+"})
    void malformedValuesAreRejectedWithoutAnyLookup(String value) {
        rejectedWith(authenticate(value), GatewayError.AUTH_MISSING);
        verifyNoInteractions(throttle);
        verify(credentials, never()).find(anyString());
    }

    @Test
    void anUnknownKeyIsInvalidAndCountsAsAFailedAttempt() {
        stored(null);

        rejectedWith(authenticate(apiKey), GatewayError.AUTH_INVALID);
        verify(throttle).recordFailure(ADDRESS);
    }

    @Test
    void aRevokedKeyIsInvalid() {
        stored(credential(ApiKeyStatus.REVOKED, null, ClientStatus.ACTIVE));

        rejectedWith(authenticate(apiKey), GatewayError.AUTH_INVALID);
        verify(throttle).recordFailure(ADDRESS);
    }

    @Test
    void aKeyIsInvalidFromTheMomentItExpires() {
        stored(credential(ApiKeyStatus.ACTIVE, NOW, ClientStatus.ACTIVE));
        rejectedWith(authenticate(apiKey), GatewayError.AUTH_INVALID);

        stored(credential(ApiKeyStatus.ACTIVE, NOW.plusMillis(1), ClientStatus.ACTIVE));
        StepVerifier.create(authenticate(apiKey)).expectNextCount(1).verifyComplete();
    }

    @Test
    void aValidKeyOfASuspendedClientIsForbiddenAndNotCountedAsAFailure() {
        stored(credential(ApiKeyStatus.ACTIVE, null, ClientStatus.SUSPENDED));

        rejectedWith(authenticate(apiKey), GatewayError.CLIENT_SUSPENDED);
        verify(throttle, never()).recordFailure(anyString());
    }

    @Test
    void aThrottledAddressIsRefusedBeforeAnyLookup() {
        when(throttle.blockedFor(ADDRESS)).thenReturn(Mono.just(Duration.ofSeconds(42)));

        StepVerifier.create(authenticate(apiKey))
                .expectErrorSatisfies(error -> {
                    ApiKeyAuthenticationException failure = (ApiKeyAuthenticationException) error;
                    assertThat(failure.error()).isEqualTo(GatewayError.AUTH_THROTTLED);
                    assertThat(failure.toRejection().retryAfter()).contains(Duration.ofSeconds(42));
                })
                .verify(Duration.ofSeconds(5));
        verify(credentials, never()).find(anyString());
    }

    @Test
    void aKeyCachedAsUsableSkipsTheThrottle() {
        ApiKeyCredential active = credential(ApiKeyStatus.ACTIVE, null, ClientStatus.ACTIVE);
        when(credentials.peek(keyHash)).thenReturn(Optional.of(active));
        when(throttle.blockedFor(ADDRESS)).thenReturn(Mono.just(Duration.ofSeconds(42)));

        StepVerifier.create(authenticate(apiKey)).expectNextCount(1).verifyComplete();
        verify(throttle, never()).blockedFor(anyString());
    }

    @Test
    void aKeyCachedAsRevokedDoesNotSkipTheThrottle() {
        when(credentials.peek(keyHash)).thenReturn(
                Optional.of(credential(ApiKeyStatus.REVOKED, null, ClientStatus.ACTIVE)));
        when(throttle.blockedFor(ADDRESS)).thenReturn(Mono.just(Duration.ofSeconds(5)));

        rejectedWith(authenticate(apiKey), GatewayError.AUTH_THROTTLED);
    }

    @Test
    void anUnreadableCredentialStoreFailsClosedWith503() {
        when(credentials.find(keyHash)).thenReturn(Mono.error(new IllegalStateException("connection refused")));

        rejectedWith(authenticate(apiKey), GatewayError.AUTH_UNAVAILABLE);
        verify(throttle, never()).recordFailure(anyString());
    }

    @Test
    void aThrottleFailureDoesNotBlockAuthentication() {
        // The throttle itself fails open; the manager must not depend on Redis being up.
        AuthFailureThrottle redisDown = new AuthFailureThrottle(failingRedis(), defaultSettings());
        ApiKeyAuthenticationManager withRedisDown = new ApiKeyAuthenticationManager(hasher, credentials, redisDown,
                Clock.fixed(NOW, ZoneOffset.UTC));
        stored(credential(ApiKeyStatus.ACTIVE, null, ClientStatus.ACTIVE));

        StepVerifier.create(withRedisDown.authenticate(ApiKeyAuthenticationToken.unauthenticated(apiKey, ADDRESS)))
                .expectNextCount(1)
                .verifyComplete();
    }

    static ReactiveStringRedisTemplate failingRedis() {
        ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), anyList()))
                .thenReturn(Flux.error(new RedisConnectionFailureException("down")));
        return redis;
    }

    static GatewayAuthProperties defaultSettings() {
        return new GatewayAuthProperties("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", Duration.ofSeconds(30),
                Duration.ofSeconds(30), 1000, Duration.ofSeconds(2),
                new GatewayAuthProperties.Throttle(true, 20, Duration.ofMinutes(1), Duration.ofMillis(250)));
    }
}
