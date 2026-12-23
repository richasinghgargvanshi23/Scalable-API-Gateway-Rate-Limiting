package com.richasingh.apigateway.gateway.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.common.event.ConfigChangeEvent;
import com.richasingh.apigateway.gateway.auth.AccessGrantCache;
import com.richasingh.apigateway.gateway.auth.CredentialCache;
import com.richasingh.apigateway.gateway.ratelimit.RateLimitPolicyStore;
import com.richasingh.apigateway.gateway.routing.RouteRefreshScheduler;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/** How each configuration event and each version-counter observation changes the gateway's caches. */
class ConfigChangeListenerTest {

    private final ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ReactiveValueOperations<String, String> values = mock(ReactiveValueOperations.class);
    private final CredentialCache credentials = mock(CredentialCache.class);
    private final AccessGrantCache grants = mock(AccessGrantCache.class);
    private final RouteRefreshScheduler routes = mock(RouteRefreshScheduler.class);
    private final RateLimitPolicyStore rateLimits = mock(RateLimitPolicyStore.class);
    private final ConfigChangeListener listener = new ConfigChangeListener(redis, JsonMapper.builder().build(),
            new ConfigEventsProperties(true, Duration.ofSeconds(5), Duration.ofMillis(100), Duration.ofSeconds(1)),
            credentials, grants, routes, rateLimits);

    private final UUID clientId = UUID.randomUUID();
    private final UUID serviceId = UUID.randomUUID();
    private final UUID apiKeyId = UUID.randomUUID();

    @BeforeEach
    void redisValues() {
        when(redis.opsForValue()).thenReturn(values);
    }

    private void counterIs(long version) {
        when(values.get(ConfigChangeEvent.VERSION_KEY)).thenReturn(Mono.just(Long.toString(version)));
        listener.pollVersion().block(Duration.ofSeconds(5));
    }

    private static String event(String type, long version, String extraFields) {
        return "{\"type\":\"" + type + "\",\"version\":" + version + extraFields
                + ",\"occurredAt\":\"2026-12-22T10:00:00Z\"}";
    }

    @Test
    void aRevokedKeyIsEvictedByHashAndId() {
        listener.handle(event("API_KEY_REVOKED", 1, ",\"clientId\":\"" + clientId + "\",\"apiKeyId\":\"" + apiKeyId
                + "\",\"apiKeyHash\":\"" + "a".repeat(64) + "\""));

        verify(credentials).evictKey("a".repeat(64), apiKeyId);
        verifyNoInteractions(grants, routes);
    }

    @Test
    void aClientChangeEvictsTheClientsKeysAndGrants() {
        listener.handle(event("CLIENT_CHANGED", 1, ",\"clientId\":\"" + clientId + "\""));

        verify(credentials).evictClient(clientId);
        verify(grants).evictClient(clientId);
        verifyNoInteractions(routes);
    }

    @Test
    void anAccessChangeEvictsTheClientsGrantsOrAllGrantsForAServiceWideChange() {
        listener.handle(event("ACCESS_CHANGED", 1, ",\"clientId\":\"" + clientId + "\",\"serviceId\":\""
                + serviceId + "\""));
        verify(grants).evictClient(clientId);

        listener.handle(event("ACCESS_CHANGED", 2, ",\"clientId\":null,\"serviceId\":\"" + serviceId + "\""));
        verify(grants).evictClient(null);
        verifyNoInteractions(credentials, routes);
    }

    @Test
    void aRouteChangeReloadsRoutesAndDropsAllGrants() {
        listener.handle(event("ROUTES_CHANGED", 1, ",\"serviceId\":\"" + serviceId + "\""));

        verify(routes).refreshNow();
        verify(grants).evictAll();
        verifyNoInteractions(credentials);
    }

    @Test
    void malformedOrUnknownMessagesChangeNothing() {
        listener.handle("not json");
        listener.handle("{\"type\":\"SOMETHING_NEW\",\"version\":2}");
        listener.handle("{\"version\":3}");

        verifyNoInteractions(credentials, grants, routes, rateLimits);
    }

    @Test
    void aRateLimitChangeReloadsThePoliciesOnly() {
        listener.handle(event("RATE_LIMITS_CHANGED", 1, ",\"clientId\":\"" + clientId + "\""));

        verify(rateLimits).refresh();
        verifyNoInteractions(credentials, grants, routes);
    }

    @Test
    void aRevocationWithoutAnyKeyIdentifierClearsTheWholeCredentialCache() {
        listener.handle(event("API_KEY_REVOKED", 1, ",\"apiKeyId\":\"not-a-uuid\""));

        verify(credentials).evictAll();
        verify(credentials, never()).evictKey(any(), any());
    }

    @Test
    void aSkippedEventVersionClearsEverything() {
        counterIs(10);
        listener.handle(event("RATE_LIMITS_CHANGED", 11, ""));
        verifyNoInteractions(credentials, grants, routes);

        listener.handle(event("RATE_LIMITS_CHANGED", 13, ""));

        verify(credentials).evictAll();
        verify(grants).evictAll();
        verify(routes).refreshNow();
        // Once for each event and once more for the reset.
        verify(rateLimits, times(3)).refresh();
        assertThat(listener.lastSeenVersion()).isEqualTo(13);
    }

    @Test
    void aVersionWhoseEventArrivesWithinTheGraceChangesNothing() throws InterruptedException {
        counterIs(5);
        when(values.get(ConfigChangeEvent.VERSION_KEY)).thenReturn(Mono.just("6"));
        Mono<Void> poll = listener.pollVersion();
        // The event for version 6 is delivered while the poll waits.
        Thread eventDelivery = Thread.ofVirtual().start(() -> listener.handle(event("RATE_LIMITS_CHANGED", 6, "")));
        poll.block(Duration.ofSeconds(5));
        eventDelivery.join();

        verifyNoInteractions(credentials, grants, routes);
        assertThat(listener.lastSeenVersion()).isEqualTo(6);
    }

    @Test
    void aVersionWithoutItsEventMeansAMissedEventAndClearsEverything() {
        counterIs(5);

        counterIs(7);

        verify(credentials).evictAll();
        verify(grants).evictAll();
        verify(routes).refreshNow();
        verify(rateLimits).refresh();
        assertThat(listener.lastSeenVersion()).isEqualTo(7);
        counterIs(7);
        verify(credentials, times(1)).evictAll();
    }

    @Test
    void aCounterThatGoesBackwardsMeansRedisLostItsDataAndClearsEverything() {
        counterIs(50);

        counterIs(0);

        verify(credentials).evictAll();
        assertThat(listener.lastSeenVersion()).isZero();
    }

    @Test
    void theFirstObservationOnlySetsTheBaseline() {
        counterIs(42);

        verifyNoInteractions(credentials, grants, routes);
        assertThat(listener.lastSeenVersion()).isEqualTo(42);
    }

    @Test
    void anUnreachableRedisIsToleratedByThePoll() {
        when(values.get(ConfigChangeEvent.VERSION_KEY))
                .thenReturn(Mono.error(new RedisConnectionFailureException("down")));

        listener.pollVersion().block(Duration.ofSeconds(5));

        verifyNoInteractions(credentials, grants, routes);
        assertThat(listener.lastSeenVersion()).isEqualTo(ConfigChangeListener.UNKNOWN_VERSION);
    }

    @Test
    void aFailureWhileApplyingAnEventIsContainedAndClearsEverything() {
        doThrow(new IllegalStateException("boom")).when(grants).evictClient(clientId);

        assertThatCode(() -> listener.handleSafely(event("ACCESS_CHANGED", 1, ",\"clientId\":\"" + clientId + "\"")))
                .doesNotThrowAnyException();

        verify(credentials).evictAll();
        verify(grants).evictAll();
        verify(routes).refreshNow();
        verify(rateLimits).refresh();
    }

    // ----- Startup: the version baseline is read before the initial configuration loads -----

    private ConfigChangeListener listener(boolean subscribe) {
        return new ConfigChangeListener(redis, JsonMapper.builder().build(),
                new ConfigEventsProperties(subscribe, Duration.ofHours(1), Duration.ofMillis(100),
                        Duration.ofMillis(500)),
                credentials, grants, routes, rateLimits);
    }

    @Test
    void startsBeforeTheWebServerAndTheConfigurationStoresButAfterTheRedisConnectionFactory() {
        assertThat(listener.getPhase())
                .isLessThan(SmartLifecycle.DEFAULT_PHASE - 2048) // the web server
                .isLessThan(new RateLimitPolicyStore(null, null).getPhase())
                .isGreaterThan(0); // the Redis connection factory
    }

    @Test
    void startReturnsOnlyOnceTheBaselineHasBeenRead() {
        ConfigChangeListener startup = listener(false);
        when(values.get(ConfigChangeEvent.VERSION_KEY)).thenReturn(Mono.just("7"));
        assertThat(startup.startupBaseline()).isEqualTo(ConfigChangeListener.StartupBaseline.PENDING);

        startup.start();
        try {
            // No waiting: the read is complete when start() returns, before any configuration store starts.
            assertThat(startup.startupBaseline()).isEqualTo(ConfigChangeListener.StartupBaseline.ESTABLISHED);
            assertThat(startup.lastSeenVersion()).isEqualTo(7);
            verifyNoInteractions(credentials, grants, routes, rateLimits);
        } finally {
            startup.stop();
        }
    }

    @Test
    void withEventsTheSubscriptionIsOpenedBeforeTheBaselineIsRead() {
        ConfigChangeListener startup = listener(true);
        doReturn(Mono.just(Flux.never())).when(redis).listenToChannelLater(ConfigChangeEvent.CHANNEL);
        when(values.get(ConfigChangeEvent.VERSION_KEY)).thenReturn(Mono.just("3"));

        startup.start();
        try {
            InOrder order = inOrder(redis, values);
            order.verify(redis).listenToChannelLater(ConfigChangeEvent.CHANNEL);
            order.verify(values).get(ConfigChangeEvent.VERSION_KEY);
            assertThat(startup.subscriptionActive()).isTrue();
            assertThat(startup.lastSeenVersion()).isEqualTo(3);
        } finally {
            startup.stop();
        }
    }

    @Test
    void aChangeAfterTheBaselineButBeforeTheFirstPollIsDetected() {
        // The exact startup race: the baseline is read, the initial loads run, then a change is committed (its
        // event lost or events disabled) before the first poll. Its version is above the baseline.
        ConfigChangeListener startup = listener(false);
        when(values.get(ConfigChangeEvent.VERSION_KEY)).thenReturn(Mono.just("10"));
        startup.start();
        try {
            when(values.get(ConfigChangeEvent.VERSION_KEY)).thenReturn(Mono.just("11"));
            startup.pollVersion().block(Duration.ofSeconds(5));

            verify(credentials).evictAll();
            verify(grants).evictAll();
            verify(routes).refreshNow();
            verify(rateLimits).refresh();
            assertThat(startup.lastSeenVersion()).isEqualTo(11);
        } finally {
            startup.stop();
        }
    }

    @Test
    void anUnreadableRedisAtStartupDoesNotBlockStartupAndTheFirstReadReloadsEverythingOnce() {
        ConfigChangeListener startup = listener(false);
        when(values.get(ConfigChangeEvent.VERSION_KEY))
                .thenReturn(Mono.error(new RedisConnectionFailureException("down")));

        startup.start();
        try {
            assertThat(startup.startupBaseline()).isEqualTo(ConfigChangeListener.StartupBaseline.UNAVAILABLE);
            assertThat(startup.versionPollFailing()).isTrue();
            assertThat(startup.lastSeenVersion()).isEqualTo(ConfigChangeListener.UNKNOWN_VERSION);
            verifyNoInteractions(credentials, grants, routes, rateLimits);

            // Redis is back: changes made since startup cannot be ruled out, so everything is reloaded, once.
            when(values.get(ConfigChangeEvent.VERSION_KEY)).thenReturn(Mono.just("4"));
            startup.pollVersion().block(Duration.ofSeconds(5));
            startup.pollVersion().block(Duration.ofSeconds(5));

            verify(credentials, times(1)).evictAll();
            verify(grants, times(1)).evictAll();
            verify(routes, times(1)).refreshNow();
            verify(rateLimits, times(1)).refresh();
            assertThat(startup.lastSeenVersion()).isEqualTo(4);
            assertThat(startup.versionPollFailing()).isFalse();
        } finally {
            startup.stop();
        }
    }

    @Test
    void aRedisThatDoesNotAnswerAtStartupEndsTheStartupStepAfterTheTimeout() {
        ConfigChangeListener startup = listener(false);
        when(values.get(ConfigChangeEvent.VERSION_KEY)).thenReturn(Mono.never());

        startup.start();
        try {
            assertThat(startup.startupBaseline()).isEqualTo(ConfigChangeListener.StartupBaseline.UNAVAILABLE);
            verifyNoInteractions(credentials, grants, routes, rateLimits);
        } finally {
            startup.stop();
        }
    }
}
