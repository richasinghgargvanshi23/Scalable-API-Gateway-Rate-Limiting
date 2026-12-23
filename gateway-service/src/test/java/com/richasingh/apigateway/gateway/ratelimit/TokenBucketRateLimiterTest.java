package com.richasingh.apigateway.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.richasingh.apigateway.gateway.ratelimit.TokenBucketPolicy.Scope;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

/** Redis failures, timeouts and the circuit breaker, with a mocked Redis. The script itself: TokenBucketScriptIT. */
class TokenBucketRateLimiterTest {

    private static final TokenBucketPolicy POLICY = new TokenBucketPolicy(UUID.randomUUID(), Scope.CLIENT, 5, 2, 10);

    private final ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
    private final RateLimitProperties properties = new RateLimitProperties(true, Duration.ofMillis(100),
            Duration.ofSeconds(60), Duration.ofSeconds(5), Duration.ofSeconds(5),
            new RateLimitProperties.DefaultPolicy(true, 100, 100, 60),
            new RateLimitProperties.CircuitBreaker(50, 4, 4, Duration.ofMillis(300), 1));
    private final TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(redis, properties);

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void redisAnswers(Flux reply) {
        when(redis.execute(any(RedisScript.class), anyList(), anyList())).thenReturn(reply);
    }

    @Test
    void sendsThePolicyAndAsksForRedisServerTime() {
        redisAnswers(Flux.just(List.of(1L, 4L, 0L, 5_000L)));

        StepVerifier.create(limiter.tryConsume("apigw:rl:p:x:y", POLICY))
                .expectNext(new RateLimitDecision(true, 5, 4, 0, 5_000))
                .verifyComplete();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> args = ArgumentCaptor.forClass(List.class);
        verify(redis).execute(eq(TokenBucketRateLimiter.SCRIPT), eq(List.of("apigw:rl:p:x:y")), args.capture());
        // capacity, replenish tokens, period in ms, tokens requested, '' = use Redis TIME (never a gateway clock)
        assertThat(args.getValue()).containsExactly("5", "2", "10000", "1", "");
        assertCalls(1, 0, 0, 0);
    }

    @Test
    void theDecisionIsNotDeliveredOnTheRedisReplyThread() {
        // Lettuce emits all replies of a connection on one I/O thread; the request must continue elsewhere.
        Scheduler redisIo = Schedulers.newSingle("redis-io");
        try {
            redisAnswers(Flux.just(List.of(1L, 4L, 0L, 5_000L)).publishOn(redisIo));

            StepVerifier.create(limiter.tryConsume("k", POLICY).map(decision -> Thread.currentThread().getName()))
                    .assertNext(thread -> assertThat(thread).doesNotStartWith("redis-io"))
                    .verifyComplete();
        } finally {
            redisIo.dispose();
        }
    }

    @Test
    void aRedisErrorMeansUnavailable() {
        redisAnswers(Flux.error(new RedisConnectionFailureException("refused")));

        StepVerifier.create(limiter.tryConsume("k", POLICY))
                .expectError(RateLimitUnavailableException.class)
                .verify();
        assertCalls(0, 0, 1, 0);
    }

    @Test
    void aSlowRedisMeansUnavailableAfterTheTimeout() {
        redisAnswers(Flux.never());

        long start = System.nanoTime();
        StepVerifier.create(limiter.tryConsume("k", POLICY))
                .expectError(RateLimitUnavailableException.class)
                .verify(Duration.ofSeconds(5));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        assertCalls(0, 1, 0, 0);
    }

    @Test
    void aMalformedReplyMeansUnavailable() {
        redisAnswers(Flux.just(List.of(1L)));

        StepVerifier.create(limiter.tryConsume("k", POLICY))
                .expectError(RateLimitUnavailableException.class)
                .verify();
        assertCalls(0, 0, 1, 0);
    }

    @Test
    void repeatedFailuresOpenTheCircuitSoRedisIsNoLongerCalledAndItRecovers() throws InterruptedException {
        redisAnswers(Flux.error(new RedisConnectionFailureException("refused")));
        for (int i = 0; i < 4; i++) {
            StepVerifier.create(limiter.tryConsume("k", POLICY)).expectError(RateLimitUnavailableException.class)
                    .verify();
        }
        assertThat(limiter.circuitState()).isEqualTo(CircuitBreaker.State.OPEN);

        // While open: an immediate refusal, no Redis call (no retry storm).
        for (int i = 0; i < 10; i++) {
            StepVerifier.create(limiter.tryConsume("k", POLICY)).expectError(RateLimitUnavailableException.class)
                    .verify();
        }
        verify(redis, times(4)).execute(any(RedisScript.class), anyList(), anyList());

        // After the open period one trial call goes through; Redis is back, so the circuit closes.
        Thread.sleep(400);
        redisAnswers(Flux.just(List.of(1L, 4L, 0L, 5_000L)));
        StepVerifier.create(limiter.tryConsume("k", POLICY)).expectNextCount(1).verifyComplete();
        assertThat(limiter.circuitState()).isEqualTo(CircuitBreaker.State.CLOSED);
        // The counters behind gateway.ratelimit.redis.calls{result}.
        assertCalls(1, 0, 4, 10);
    }

    private void assertCalls(long success, long timeout, long error, long circuitOpen) {
        assertThat(limiter.calls(TokenBucketRateLimiter.CallResult.SUCCESS)).as("success").isEqualTo(success);
        assertThat(limiter.calls(TokenBucketRateLimiter.CallResult.TIMEOUT)).as("timeout").isEqualTo(timeout);
        assertThat(limiter.calls(TokenBucketRateLimiter.CallResult.ERROR)).as("error").isEqualTo(error);
        assertThat(limiter.calls(TokenBucketRateLimiter.CallResult.CIRCUIT_OPEN)).as("circuit open")
                .isEqualTo(circuitOpen);
    }

    @Test
    void anEmptyBucketIsAnAnswerNotAFailure() {
        redisAnswers(Flux.just(List.of(0L, 0L, 5_000L, 25_000L)));
        for (int i = 0; i < 10; i++) {
            StepVerifier.create(limiter.tryConsume("k", POLICY))
                    .expectNext(new RateLimitDecision(false, 5, 0, 5_000, 25_000))
                    .verifyComplete();
        }
        assertThat(limiter.circuitState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }
}
