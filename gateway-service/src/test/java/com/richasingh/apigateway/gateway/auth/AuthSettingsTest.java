package com.richasingh.apigateway.gateway.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.gateway.events.ConfigEventsProperties;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

/** Binding and validation of the authentication and configuration-event settings, and throttle fail-open. */
class AuthSettingsTest {

    private static final String PEPPER = Base64.getEncoder().encodeToString(new byte[32]);

    private static <T> T bind(String prefix, Class<T> type, Map<String, String> values) {
        return new Binder(new MapConfigurationPropertySource(values)).bindOrCreate(prefix, type);
    }

    private static GatewayAuthProperties auth(Map<String, String> extra) {
        Map<String, String> values = new HashMap<>(Map.of("gateway.auth.api-key-pepper", PEPPER));
        values.putAll(extra);
        return bind("gateway.auth", GatewayAuthProperties.class, values);
    }

    @Test
    void authDefaults() {
        GatewayAuthProperties properties = auth(Map.of());

        assertThat(properties.cacheTtl()).isEqualTo(Duration.ofSeconds(30));
        assertThat(properties.negativeCacheTtl()).isEqualTo(Duration.ofSeconds(30));
        assertThat(properties.cacheMaximumSize()).isEqualTo(100_000);
        assertThat(properties.lookupTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(properties.throttle().enabled()).isTrue();
        assertThat(properties.throttle().maxFailures()).isEqualTo(20);
        assertThat(properties.throttle().window()).isEqualTo(Duration.ofMinutes(1));
        assertThat(properties.pepperBytes()).hasSize(32);
    }

    @Test
    void theGatewayDoesNotStartWithoutAPepper() {
        assertThatThrownBy(() -> bind("gateway.auth", GatewayAuthProperties.class, Map.of()))
                .isInstanceOf(BindException.class)
                .hasStackTraceContaining("set the API_KEY_PEPPER environment variable");
    }

    @Test
    void aShortOrNonBase64PepperIsRefusedWithoutRevealingIt() {
        String shortPepper = Base64.getEncoder().encodeToString("only-sixteen-byt".getBytes());
        assertThatThrownBy(() -> auth(Map.of("gateway.auth.api-key-pepper", shortPepper)))
                .hasStackTraceContaining("must decode to at least 32 bytes")
                .satisfies(error -> assertThat(stackTraceOf(error)).doesNotContain(shortPepper));

        String notBase64 = "this is not base64 but a leaked secret!";
        assertThatThrownBy(() -> auth(Map.of("gateway.auth.api-key-pepper", notBase64)))
                .hasStackTraceContaining("must be standard Base64-encoded")
                .satisfies(error -> assertThat(stackTraceOf(error)).doesNotContain(notBase64));
    }

    @Test
    void thePepperIsNeverPrinted() {
        assertThat(auth(Map.of()).toString()).doesNotContain(PEPPER).contains("apiKeyPepper=****");
    }

    @Test
    void invalidLimitsStopStartup() {
        assertThatThrownBy(() -> auth(Map.of("gateway.auth.cache-ttl", "0s"))).isInstanceOf(BindException.class);
        assertThatThrownBy(() -> auth(Map.of("gateway.auth.cache-maximum-size", "0")))
                .isInstanceOf(BindException.class);
        assertThatThrownBy(() -> auth(Map.of("gateway.auth.throttle.max-failures", "0")))
                .isInstanceOf(BindException.class);
    }

    @Test
    void configEventDefaults() {
        ConfigEventsProperties events = bind("gateway.config-events", ConfigEventsProperties.class, Map.of());

        assertThat(events.subscribe()).isTrue();
        assertThat(events.versionPollInterval()).isEqualTo(Duration.ofSeconds(5));
        assertThat(events.missedEventGrace()).isEqualTo(Duration.ofSeconds(1));
        assertThatThrownBy(() -> bind("gateway.config-events", ConfigEventsProperties.class,
                Map.of("gateway.config-events.version-poll-interval", "10ms"))).isInstanceOf(BindException.class);
    }

    @Test
    void theThrottleFailsOpenWhenRedisIsDown() {
        AuthFailureThrottle throttle = new AuthFailureThrottle(ApiKeyAuthenticationManagerTest.failingRedis(),
                ApiKeyAuthenticationManagerTest.defaultSettings());

        StepVerifier.create(throttle.blockedFor("203.0.113.7")).verifyComplete();
        StepVerifier.create(throttle.recordFailure("203.0.113.7")).verifyComplete();
    }

    @Test
    void theThrottleFailsOpenWhenRedisHangs() {
        ReactiveStringRedisTemplate hanging = mock(ReactiveStringRedisTemplate.class);
        when(hanging.execute(any(RedisScript.class), anyList(), anyList())).thenReturn(Flux.never());
        AuthFailureThrottle throttle = new AuthFailureThrottle(hanging, ApiKeyAuthenticationManagerTest.defaultSettings());

        StepVerifier.create(throttle.blockedFor("203.0.113.7")).expectComplete().verify(Duration.ofSeconds(2));
    }

    @Test
    void aDisabledThrottleNeverCallsRedis() {
        ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
        AuthFailureThrottle throttle = new AuthFailureThrottle(redis,
                auth(Map.of("gateway.auth.throttle.enabled", "false")));

        StepVerifier.create(throttle.blockedFor("203.0.113.7")).verifyComplete();
        StepVerifier.create(throttle.recordFailure("203.0.113.7")).verifyComplete();
        verifyNoInteractions(redis);
    }

    private static String stackTraceOf(Throwable error) {
        StringWriter out = new StringWriter();
        error.printStackTrace(new PrintWriter(out));
        return out.toString();
    }
}
