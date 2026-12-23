package com.richasingh.apigateway.admin.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.common.event.ConfigChangeEvent;
import com.richasingh.apigateway.common.event.ConfigChangeType;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.databind.json.JsonMapper;

class ConfigChangePublisherTest {

    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final JsonMapper json = JsonMapper.builder().build();
    private final ConfigChangePublisher publisher =
            new ConfigChangePublisher(redis, json, Clock.fixed(NOW, ZoneOffset.UTC));

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
    }

    @Test
    void incrementsTheVersionThenPublishesTheEventWithThatVersion() {
        UUID clientId = UUID.randomUUID();
        UUID keyId = UUID.randomUUID();
        when(values.increment(ConfigChangeEvent.VERSION_KEY)).thenReturn(42L);

        publisher.publish(ConfigChange.apiKeyRevoked(clientId, keyId, "a".repeat(64)));

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(redis).convertAndSend(eq(ConfigChangeEvent.CHANNEL), message.capture());
        ConfigChangeEvent event = json.readValue(message.getValue(), ConfigChangeEvent.class);
        assertThat(event.type()).isEqualTo(ConfigChangeType.API_KEY_REVOKED);
        assertThat(event.version()).isEqualTo(42L);
        assertThat(event.clientId()).isEqualTo(clientId);
        assertThat(event.apiKeyId()).isEqualTo(keyId);
        assertThat(event.apiKeyHash()).isEqualTo("a".repeat(64));
        assertThat(event.occurredAt()).isEqualTo(NOW);
        assertThat(publisher.published()).isEqualTo(1);
        assertThat(publisher.failed()).isZero();
    }

    @Test
    void aRedisFailureIsLoggedAndNotPropagatedBecauseTheChangeIsAlreadyCommitted() {
        when(values.increment(ConfigChangeEvent.VERSION_KEY)).thenThrow(new RedisConnectionFailureException("down"));

        assertThatNoException().isThrownBy(() -> publisher.publish(ConfigChange.routesChanged(UUID.randomUUID())));
        verify(redis, never()).convertAndSend(anyString(), anyString());
        assertThat(publisher.published()).isZero();
        assertThat(publisher.failed()).isEqualTo(1);
    }

    @Test
    void aPublishFailureIsAlsoSwallowed() {
        when(values.increment(ConfigChangeEvent.VERSION_KEY)).thenReturn(1L);
        when(redis.convertAndSend(anyString(), anyString())).thenThrow(new RedisConnectionFailureException("down"));

        assertThatNoException().isThrownBy(() -> publisher.publish(ConfigChange.clientChanged(UUID.randomUUID())));
        assertThat(publisher.published()).isZero();
        assertThat(publisher.failed()).isEqualTo(1);
    }
}
