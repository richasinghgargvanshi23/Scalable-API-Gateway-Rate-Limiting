package com.richasingh.apigateway.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.richasingh.apigateway.gateway.ratelimit.TokenBucketPolicy.Scope;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** Settings binding and validation, policy bounds, and reading the script's reply. */
class RateLimitSettingsTest {

    static RateLimitProperties defaults() {
        return bind(Map.of());
    }

    private static RateLimitProperties bind(Map<String, String> values) {
        return new Binder(new MapConfigurationPropertySource(values))
                .bindOrCreate("gateway.rate-limit", RateLimitProperties.class);
    }

    @Test
    void defaultsAreSensible() {
        RateLimitProperties properties = defaults();

        assertThat(properties.enabled()).isTrue();
        assertThat(properties.redisTimeout()).isEqualTo(Duration.ofMillis(200));
        assertThat(properties.failClosedRetryAfter()).isEqualTo(Duration.ofSeconds(5));
        assertThat(properties.defaultPolicy())
                .isEqualTo(new RateLimitProperties.DefaultPolicy(true, 100, 100, 60));
        assertThat(properties.circuitBreaker().waitDurationInOpenState()).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void anInvalidDefaultPolicyStopsStartup() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new RateLimitProperties.DefaultPolicy(true, 0, 1, 1))
                .withMessageContaining("burst capacity");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new RateLimitProperties.DefaultPolicy(true, 1, 100_001, 1))
                .withMessageContaining("replenish tokens");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new RateLimitProperties.DefaultPolicy(false, 1, 1, 0))
                .withMessageContaining("replenish period");
    }

    @Test
    void invalidTimingAndBreakerSettingsAreRejected() {
        assertThatThrownBy(() -> bind(Map.of("gateway.rate-limit.redis-timeout", "0s")))
                .rootCause().hasMessageContaining("redis-timeout");
        assertThatThrownBy(() -> bind(Map.of("gateway.rate-limit.policy-refresh-interval", "500ms")))
                .rootCause().hasMessageContaining("at least 1s");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new RateLimitProperties.CircuitBreaker(0, 20, 5, Duration.ofSeconds(5), 3));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new RateLimitProperties.CircuitBreaker(50, 0, 5, Duration.ofSeconds(5), 3));
    }

    @Test
    void policiesRespectTheSharedBoundsAndOnlyTheDefaultHasNoId() {
        assertThat(TokenBucketPolicy.boundsProblem(100_000, 100_000, 3_600)).isNull();
        assertThat(TokenBucketPolicy.boundsProblem(1, 1, 1)).isNull();
        assertThat(TokenBucketPolicy.boundsProblem(100_001, 1, 1)).isNotNull();
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new TokenBucketPolicy(null, Scope.CLIENT, 1, 1, 1));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new TokenBucketPolicy(UUID.randomUUID(), Scope.DEFAULT, 1, 1, 1));
    }

    @Test
    void theScriptReplyIsReadInEitherShape() {
        RateLimitDecision flat = RateLimitDecision.fromScriptReply(List.of(1L, 4L, 0L, 1200L), 5);
        RateLimitDecision nested = RateLimitDecision.fromScriptReply(List.of(List.of(0L, 0L, 600L, 3000L)), 5);

        assertThat(flat).isEqualTo(new RateLimitDecision(true, 5, 4, 0, 1200));
        assertThat(nested).isEqualTo(new RateLimitDecision(false, 5, 0, 600, 3000));
    }

    @Test
    void anUnexpectedScriptReplyIsAnError() {
        assertThatIllegalStateException().isThrownBy(() -> RateLimitDecision.fromScriptReply(List.of(1L, 2L), 5));
        assertThatIllegalStateException()
                .isThrownBy(() -> RateLimitDecision.fromScriptReply(List.of(2L, 0L, 0L, 0L), 5));
        assertThatIllegalStateException()
                .isThrownBy(() -> RateLimitDecision.fromScriptReply(List.of("1", 0L, 0L, 0L), 5));
    }

    @Test
    void headersUseWholeSecondsRoundedUp() {
        Map<String, String> headers = RateLimitGlobalFilter.headers(new RateLimitDecision(true, 10, 3, 0, 1_001));

        assertThat(headers).containsExactly(
                Map.entry(RateLimitGlobalFilter.LIMIT_HEADER, "10"),
                Map.entry(RateLimitGlobalFilter.REMAINING_HEADER, "3"),
                Map.entry(RateLimitGlobalFilter.RESET_HEADER, "2"));
        assertThat(RateLimitGlobalFilter.ceilSeconds(0)).isZero();
        assertThat(RateLimitGlobalFilter.ceilSeconds(1)).isEqualTo(1);
        assertThat(RateLimitGlobalFilter.ceilSeconds(60_000)).isEqualTo(60);
    }
}
